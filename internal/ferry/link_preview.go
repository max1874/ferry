package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const maxPreviewURL = 4096

type linkPreview struct {
	Title       string        `json:"title"`
	Description string        `json:"description"`
	Image       *previewImage `json:"image"`
}

type previewImage struct {
	Type string `json:"type"`
	Data []byte `json:"data"` // encoding/json uses padded standard base64.
}

type previewSlots struct {
	mu     sync.Mutex
	active map[string]bool
}

func (p *previewSlots) acquire(device string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.active[device] || len(p.active) >= 4 {
		return false
	}
	if p.active == nil {
		p.active = make(map[string]bool)
	}
	p.active[device] = true
	return true
}

func (p *previewSlots) release(device string) {
	p.mu.Lock()
	defer p.mu.Unlock()
	delete(p.active, device)
}

var previewCloser = map[rune]rune{'(': ')', '[': ']', '{': '}', '<': '>', '"': '"', '\'': '\'', '“': '”', '‘': '’'}

// Match the original token, never a normalized URL or a substring (a URL can
// itself contain another complete URL). Like the clients, peel prose wrappers
// only at whitespace boundaries and retain a trailing dot segment.
func messageHasPreviewLink(text, raw string) bool {
	for word := range strings.FieldsFuncSeq(text, func(r rune) bool { return r == '\ufeff' || unicode.IsSpace(r) && r != '\u0085' }) {
		if len(word) > maxPreviewURL {
			continue
		}
		start := strings.TrimLeftFunc(word, func(r rune) bool { return previewCloser[r] != 0 })
		end := strings.TrimRight(start, ".,;!?")
		if strings.HasSuffix(end, "/") && strings.HasPrefix(start[len(end):], ".") {
			end = start
		}
		prefix := word[:len(word)-len(start)]
		for len(prefix) > 0 {
			r, n := utf8.DecodeLastRuneInString(prefix)
			var matched bool
			end, matched = strings.CutSuffix(end, string(previewCloser[r]))
			if !matched {
				break
			}
			prefix = prefix[:len(prefix)-n]
		}
		if end == raw {
			return true
		}
	}
	return false
}

func (s *Store) checkPreviewLink(ctx context.Context, device, id, raw string) error {
	var live, available bool
	var text sql.NullString
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?), EXISTS(SELECT 1 FROM timelines WHERE id = ?),
		(SELECT m.text_body FROM messages m WHERE m.timeline_id = ? AND m.id = ? AND m.kind = 'text'
		 AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)
		 AND NOT EXISTS (SELECT 1 FROM message_dismissed_previews WHERE message_id=m.id AND url=?))`,
		device, timelineID(ctx), timelineID(ctx), id, raw).Scan(&live, &available, &text)
	switch {
	case err != nil:
		return err
	case !live:
		return ErrUnauthorized
	case !available:
		return ErrTimelineNotFound
	case !text.Valid || !messageHasPreviewLink(text.String, raw):
		return ErrNotFound
	default:
		return nil
	}
}

func (s *server) linkPreview(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, 415, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	switch enabled, err := s.store.linkPreviewsEnabled(r.Context()); {
	case err != nil:
		s.internalError(w, err)
		return
	case !enabled:
		writeError(w, http.StatusForbidden, "link_previews_off", "link previews are off on this server")
		return
	}
	device, id := currentDevice(r).ID, r.PathValue("message_id")
	if !s.previews.acquire(device) {
		writeError(w, 429, "preview_busy", "another preview is in progress")
		return
	}
	defer s.previews.release(device)
	deadline := time.Now().Add(12 * time.Second)
	ctx, cancel := context.WithDeadline(r.Context(), deadline)
	defer cancel()
	controller := http.NewResponseController(w)
	if err := controller.SetWriteDeadline(deadline.Add(2 * time.Second)); err != nil && !errors.Is(err, http.ErrNotSupported) {
		s.internalError(w, err)
		return
	}
	if err := controller.SetReadDeadline(deadline); err != nil && !errors.Is(err, http.ErrNotSupported) {
		s.internalError(w, err)
		return
	}
	var token strictString
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 32<<10), map[string]func(*json.Decoder) error{
		"url": func(d *json.Decoder) error { return d.Decode(&token) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, 413, "payload_too_large", "request body is too large")
		return
	}
	raw := string(token)
	page := previewURL(raw)
	if err != nil || page == nil {
		writeError(w, 400, "invalid_request", "expected an eligible public page URL")
		return
	}
	allowed := func() bool {
		enabled, settingErr := s.store.linkPreviewsEnabled(ctx)
		if settingErr != nil {
			s.internalError(w, settingErr)
			return false
		}
		if !enabled {
			writeError(w, http.StatusForbidden, "link_previews_off", "link previews are off on this server")
			return false
		}
		err := s.store.checkPreviewLink(ctx, device, id, raw)
		switch {
		case errors.Is(err, ErrUnauthorized):
			s.unauthorized(w)
		case errors.Is(err, ErrTimelineNotFound):
			writeTimelineNotFound(w)
		case errors.Is(err, ErrNotFound):
			writeError(w, 404, "not_found", "link is not in a current text message")
		case err != nil:
			s.internalError(w, err)
		}
		return err == nil
	}
	if !allowed() {
		return
	}
	var card linkPreview
	if video := youtubeVideoID(page); video != "" {
		// Title first. Sequential reads keep the existing one-socket-per-slot
		// bound. Both share a deadline leaving time for the final live check;
		// a slow optional description gets at most two additional seconds.
		end, _ := ctx.Deadline()
		reserve := min(500*time.Millisecond, time.Until(end)/4)
		fetchCtx, finish := context.WithDeadline(ctx, end.Add(-reserve))
		defer finish()
		watch := youtubeWatchURL(video)
		body, _ := s.readPreview(fetchCtx, youtubeOEmbedURL(watch), previewJSON)
		title := youtubeTitle(body, video)
		card.Title = boundedPreviewText(title, 200)
		if fetchCtx.Err() == nil {
			if !allowed() {
				return
			}
			headCtx, cancelHead := context.WithTimeout(fetchCtx, 2*time.Second)
			head, _ := s.readPreview(headCtx, watch, previewWatchHead)
			cancelHead()
			card.Description = youtubeDescription(head, title, video)
		}
	} else {
		body, _ := s.readPreview(ctx, page, previewHTML)
		var img *url.URL
		card, img = readPreviewHead(body, page)
		if img != nil {
			if !allowed() {
				return
			}
			data, typ := s.readPreview(ctx, img, previewPhoto)
			card.Image = decodePreviewImage(data, typ)
		}
	}
	if !allowed() {
		return
	}
	if card.Title == "" && card.Description == "" && card.Image == nil {
		writeError(w, 422, "preview_unavailable", "no useful preview available")
		return
	}
	writeJSON(w, http.StatusOK, card)
}
