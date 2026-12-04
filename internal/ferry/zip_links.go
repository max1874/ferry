package ferry

import (
	"context"
	"errors"
	"io"
	"net/http"
	"sync"
	"time"
)

const (
	zipLinkLifetime = 2 * time.Minute // admission only; never a retention period for ZIP bytes
	maxZIPLinks     = 64
	maxZIPReaders   = 2
)

// Separate from both device credentials and individual download/status tickets.
// No archive exists at issuance. Even an active reader holds only its grant.
type zipLinks struct {
	mu      sync.Mutex
	entries map[[32]byte]zipGrant
	active  map[[32]byte]bool
}

// A grant covers the messages that existed when it was issued (sequence <=
// last). Later messages and stars on other devices never touch it; an edit
// or star inside it does, and a recalled file ends the stream when it is
// missing from the listing or its blob.
type zipGrant struct {
	deviceID, archiveID string
	last, edits, stars  int64
	expiresAt           time.Time
	group               *groupZIPSelection // nil only for a full ZIP
}

func (l *zipLinks) issue(hash [32]byte, grant zipGrant, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.entries == nil {
		l.entries = make(map[[32]byte]zipGrant)
	}
	for key, g := range l.entries {
		if !now.Before(g.expiresAt) {
			delete(l.entries, key)
		}
	}
	if len(l.entries) >= maxZIPLinks {
		return false
	}
	l.entries[hash] = grant
	return true
}

func (l *zipLinks) lookup(hash [32]byte, now time.Time) (zipGrant, bool) {
	l.mu.Lock()
	defer l.mu.Unlock()
	g, ok := l.entries[hash]
	if !ok || !now.Before(g.expiresAt) {
		delete(l.entries, hash)
		return zipGrant{}, false
	}
	return g, true
}

func (l *zipLinks) start(hash [32]byte) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.active) >= maxZIPReaders || l.active[hash] {
		return false
	}
	if l.active == nil {
		l.active = make(map[[32]byte]bool)
	}
	l.active[hash] = true
	return true
}

func (l *zipLinks) finish(hash [32]byte) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.active, hash)
}

// One live SQL snapshot binds the issuer, the exact selection and the
// snapshot bounds. Never hold this (or a page's) connection across a network write.
func (s *Store) zipIdentity(ctx context.Context, deviceID string, group *groupZIPSelection) (g zipGrant, err error) {
	complete := `1`
	args := []any{deviceID}
	if group != nil {
		where, params := group.filter()
		complete = `(SELECT count(*) FROM messages m WHERE ` + where + `) = ?`
		args = append(args, params...)
		args = append(args, len(group.ids))
	}
	var live, matched bool
	err = s.db.QueryRowContext(ctx, `SELECT archive_id, EXISTS(SELECT 1 FROM devices WHERE id=?), `+complete+`,
		(SELECT COALESCE(max(sequence),0) FROM messages), (SELECT COALESCE(max(sequence),0) FROM message_edits),
		(SELECT COALESCE(max(sequence),0) FROM message_favorites)
		FROM export_state WHERE singleton=1`, args...).Scan(&g.archiveID, &live, &matched, &g.last, &g.edits, &g.stars)
	switch {
	case err != nil:
		return zipGrant{}, err
	case !live:
		return zipGrant{}, ErrUnauthorized
	case !matched:
		return zipGrant{}, ErrNotFound
	}
	g.deviceID, g.group = deviceID, group
	return g, nil
}

func (g zipGrant) check(ctx context.Context, store *Store) error {
	// Only the transcript shows edits and stars; a group has none.
	var archive string
	var live, changed bool
	err := store.db.QueryRowContext(ctx, `SELECT archive_id, EXISTS(SELECT 1 FROM devices WHERE id=?),
		? AND (EXISTS(SELECT 1 FROM message_edits e JOIN messages m ON m.id=e.message_id WHERE e.sequence>? AND m.sequence<=?)
			OR EXISTS(SELECT 1 FROM message_favorites f JOIN messages m ON m.id=f.message_id WHERE f.sequence>? AND m.sequence<=?))
		FROM export_state WHERE singleton=1`, g.deviceID, g.group == nil, g.edits, g.last, g.stars, g.last).Scan(&archive, &live, &changed)
	switch {
	case err != nil:
		return err
	case !live:
		return ErrUnauthorized
	case changed || archive != g.archiveID:
		return errExportChanged
	}
	return nil
}

func (s *server) createZIPLink(w http.ResponseWriter, r *http.Request) {
	// Read at most one byte, including when the request uses chunked framing.
	empty := r.ContentLength <= 0
	if empty {
		var probe [1]byte
		_, err := io.ReadFull(r.Body, probe[:])
		empty = err == io.EOF
	}
	if !empty {
		writeError(w, http.StatusBadRequest, "invalid_request", "ZIP link requests must have no body")
		return
	}
	s.issueZIPLink(w, r, nil)
}

func (s *server) issueZIPLink(w http.ResponseWriter, r *http.Request, group *groupZIPSelection) {
	deviceID := currentDevice(r).ID
	grant, err := s.store.zipIdentity(r.Context(), deviceID, group)
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "selection is not available in this batch")
		return
	}
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	if !validID(grant.archiveID) {
		s.internalError(w, errors.New("invalid stored export identity"))
		return
	}
	ticket, hash, err := newDeviceToken()
	if err != nil {
		s.internalError(w, err)
		return
	}
	now := s.now()
	grant.expiresAt = now.Add(zipLinkLifetime)
	if !s.zipLinks.issue(hash, grant, now) {
		writeError(w, http.StatusTooManyRequests, "export_busy", "too many outstanding ZIP links")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{
		"url": "/api/v1/export/downloads/" + ticket, "expires_at": grant.expiresAt.UTC().Format(time.RFC3339Nano),
	})
}
