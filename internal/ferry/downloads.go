package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"mime"
	"net/http"
	"path"
	"strings"
	"sync"
	"time"
)

// downloadLinkLifetime bounds how long a download URL works. A link is reused
// within it rather than spent on first use: an in-app WebView may probe the
// URL and then hand it to the system browser, which requests it again.
const downloadLinkLifetime = 5 * time.Minute

// A GET admitted before expiry may use the whole file transfer budget. Allow
// one last poll after a late finish, without renewing the byte URL.
const downloadResultGrace = time.Minute

// downloadLinks holds short-lived URLs that each grant one file without the
// Bearer header, for browsers that can only save a file by navigating to it.
// They live in memory only: a restart ends them, and nothing reaches disk.
type downloadLinks struct {
	mu      sync.Mutex
	entries map[[32]byte]downloadLink
}

type downloadLink struct {
	messageID   string
	deviceID    string
	timelineID  string
	expiresAt   time.Time // admission deadline, never extended
	statusUntil time.Time
	active      int    // full GETs only; HEAD and Range probes are not attempts
	result      string // pending, failed, or sent; active attempts take precedence
}

func (l *downloadLinks) add(hash [32]byte, link downloadLink, now time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for key, entry := range l.entries {
		if !now.Before(entry.statusUntil) {
			delete(l.entries, key)
		}
	}
	link.result = "pending"
	link.statusUntil = link.expiresAt
	l.entries[hash] = link
}

// retainedLocked may keep status beyond the admission deadline, but never
// beyond its own deadline, not even for a stuck response writer.
func (l *downloadLinks) retainedLocked(hash [32]byte, now time.Time) (downloadLink, bool) {
	link, ok := l.entries[hash]
	if ok && !now.Before(link.statusUntil) {
		delete(l.entries, hash)
		return downloadLink{}, false
	}
	return link, ok
}

func (l *downloadLinks) start(hash [32]byte, now time.Time, fullGET bool) (downloadLink, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	link, ok := l.retainedLocked(hash, now)
	if !ok || !now.Before(link.expiresAt) {
		return downloadLink{}, false
	}
	if fullGET {
		link.active++
		link.statusUntil = now.Add(fileTransferTimeout + downloadResultGrace)
		l.entries[hash] = link
	}
	return link, true
}

func (l *downloadLinks) finish(hash [32]byte, now time.Time, sent bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	link, ok := l.retainedLocked(hash, now)
	if !ok {
		return
	}
	link.active--
	// A failed sibling can't erase an earlier complete GET.
	if sent {
		link.result = "sent"
	} else if link.result != "sent" {
		link.result = "failed"
	}
	if link.active == 0 {
		link.statusUntil = link.expiresAt
		if !now.Before(link.expiresAt) {
			link.statusUntil = now.Add(downloadResultGrace)
		}
	}
	l.entries[hash] = link
}

func (l *downloadLinks) remove(hash [32]byte) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.entries, hash)
}

func (l *downloadLinks) status(hash [32]byte, now time.Time, deviceID string) (downloadLink, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	link, ok := l.retainedLocked(hash, now)
	if !ok || link.deviceID != deviceID {
		return downloadLink{}, false
	}
	return link, true
}

// An individual file ticket doesn't pin a conversation revision. Changes to
// other messages don't revoke the ticket; losing its timeline or issuer does.
func (link downloadLink) checkIssuer(ctx context.Context, s *Store) error {
	var live bool
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id=?)
		FROM timelines WHERE id=?`, link.deviceID, link.timelineID).Scan(&live)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return ErrTimelineNotFound
	case err != nil:
		return err
	case !live:
		return ErrUnauthorized
	}
	return nil
}

func (s *server) admitDownloadLink(w http.ResponseWriter, ctx context.Context, hash [32]byte, link downloadLink) bool {
	switch err := link.checkIssuer(ctx, s.store); {
	case err == nil:
		return true
	case errors.Is(err, ErrUnauthorized), errors.Is(err, ErrTimelineNotFound):
		s.links.remove(hash)
		s.downloadLinkNotFound(w)
	default:
		s.internalError(w, err)
	}
	return false
}

// Set no-store before authentication so rejected status reads aren't cached either.
func noStore(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		next.ServeHTTP(w, r)
	})
}

func (s *server) downloadStatus(w http.ResponseWriter, r *http.Request) {
	hash, ok := hashDeviceToken(r.PathValue("ticket"))
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	link, ok := s.links.status(hash, s.now(), currentDevice(r).ID)
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	// A failed transfer may still be reported after recall, but a removed
	// timeline no longer offers status, even to the issuing device.
	if !s.admitDownloadLink(w, r.Context(), hash, link) {
		return
	}
	if r.Method == http.MethodHead {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)
		return
	}
	state := link.result
	if link.active > 0 {
		state = "streaming"
	}
	writeJSON(w, http.StatusOK, map[string]string{"state": state})
}

func (s *server) createDownloadLink(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	link := downloadLink{deviceID: currentDevice(r).ID, timelineID: timelineID(ctx), messageID: r.PathValue("message_id")}
	switch err := link.checkIssuer(ctx, s.store); {
	case errors.Is(err, ErrTimelineNotFound):
		writeTimelineNotFound(w)
		return
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
		return
	case err != nil:
		s.internalError(w, err)
		return
	}
	_, file, err := s.store.OpenFile(ctx, link.messageID)
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "file message was not found")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	file.Close()
	// A ticket has the same canonical 256-bit encoding as a device token, and
	// like a device token only its hash is kept.
	ticket, hash, err := newDeviceToken()
	if err != nil {
		s.internalError(w, fmt.Errorf("generate download link: %w", err))
		return
	}
	now := s.now()
	link.expiresAt = now.Add(downloadLinkLifetime)
	s.links.add(hash, link, now)
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusCreated, map[string]string{
		"url":        "/api/v1/downloads/" + ticket,
		"expires_at": link.expiresAt.UTC().Format(time.RFC3339),
	})
}

// downloadByLink sits outside the Bearer middleware. A malformed, unknown or
// expired ticket and one whose issuing device has been revoked all answer the
// same 404, so the response says nothing about which tickets exist.
func (s *server) downloadByLink(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	hash, ok := hashDeviceToken(r.PathValue("ticket"))
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	playback := r.URL.Query().Get("play") == "1"
	// Even a player that requests the whole file isn't a download attempt.
	fullGET := !playback && r.Method == http.MethodGet && len(r.Header.Values("Range")) == 0
	link, ok := s.links.start(hash, s.now(), fullGET)
	if !ok {
		s.downloadLinkNotFound(w)
		return
	}
	sent := false
	if fullGET {
		defer func() { s.links.finish(hash, s.now(), sent && r.Context().Err() == nil) }()
	}
	// Navigation and HEAD probes don't carry an authenticated content scope.
	// Resolve the file in exactly the timeline that issued this capability.
	r = r.WithContext(withTimeline(r.Context(), link.timelineID))
	if !s.admitDownloadLink(w, r.Context(), hash, link) {
		return
	}
	if !s.serveFile(w, r, link.messageID, playback) || !fullGET {
		return
	}
	// In particular a small body (or the headers of an empty file) can still
	// be buffered when Copy returns. Catch a final transport write failure.
	if err := http.NewResponseController(w).Flush(); err != nil && !errors.Is(err, http.ErrNotSupported) {
		s.logger.Printf("flush download for file %s: %v", link.messageID, err)
		return
	}
	// An already-open file can still be copied in full after it is unlinked.
	// Do not acknowledge that copy if recall happened during the transfer.
	err := s.store.db.QueryRowContext(r.Context(), `SELECT EXISTS(SELECT 1 FROM messages m
		JOIN timelines t ON t.id=m.timeline_id WHERE m.timeline_id=? AND m.id=? AND m.kind='file'
		AND NOT EXISTS(SELECT 1 FROM retractions WHERE message_id=m.id))
		AND EXISTS(SELECT 1 FROM devices WHERE id=?)`, link.timelineID, link.messageID, link.deviceID).Scan(&sent)
	if err != nil {
		s.logger.Printf("check download completion for file %s: %v", link.messageID, err)
		sent = false
	}
}

// Only generic binary uploads use the filename fallback; a suffix must not
// override an explicit media type. Never reflect upload MIME parameters.
func playbackMediaType(file *FileInfo) string {
	mediaType, _, err := mime.ParseMediaType(file.MediaType)
	if err != nil {
		return ""
	}
	if mediaType == "application/octet-stream" {
		return playbackTypeByExt(strings.ToLower(path.Ext(file.Name)))
	}
	return canonicalPlaybackType(mediaType)
}

func canonicalPlaybackType(mediaType string) string {
	switch mediaType {
	case "audio/mp4", "audio/mpeg", "audio/aac", "audio/wav", "audio/ogg", "audio/flac", "audio/webm",
		"video/mp4", "video/webm", "video/ogg", "video/quicktime", "video/x-matroska":
		return mediaType
	case "audio/m4a", "audio/x-m4a":
		return "audio/mp4"
	case "audio/mp3", "audio/x-mp3":
		return "audio/mpeg"
	case "audio/x-aac":
		return "audio/aac"
	case "audio/wave", "audio/x-wav", "audio/vnd.wave":
		return "audio/wav"
	case "audio/opus":
		return "audio/ogg"
	case "audio/x-flac":
		return "audio/flac"
	case "video/x-m4v":
		return "video/mp4"
	case "video/matroska":
		// Keep the existing player-facing MIME for both spellings; downloads keep the upload type.
		return "video/x-matroska"
	}
	return ""
}

func playbackTypeByExt(ext string) string {
	switch ext {
	case ".m4a":
		return "audio/mp4"
	case ".mp3":
		return "audio/mpeg"
	case ".aac":
		return "audio/aac"
	case ".wav":
		return "audio/wav"
	case ".ogg", ".oga", ".opus":
		return "audio/ogg"
	case ".flac":
		return "audio/flac"
	case ".weba":
		return "audio/webm"
	case ".mp4", ".m4v":
		return "video/mp4"
	case ".webm":
		return "video/webm"
	case ".ogv":
		return "video/ogg"
	case ".mov", ".qt":
		return "video/quicktime"
	case ".mkv":
		return "video/x-matroska"
	}
	return ""
}

// ServeContent removes Cache-Control on range errors. No response to a
// short-lived capability URL, including a 416, should be stored.
type playbackWriter struct{ http.ResponseWriter }

func (w playbackWriter) WriteHeader(code int) {
	w.Header().Set("Cache-Control", "no-store")
	w.ResponseWriter.WriteHeader(code)
}

func (s *server) downloadLinkNotFound(w http.ResponseWriter) {
	writeError(w, http.StatusNotFound, "not_found", "download link is invalid or has expired")
}
