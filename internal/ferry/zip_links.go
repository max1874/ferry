package ferry

import (
	"context"
	"database/sql"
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

type zipGrant struct {
	deviceID, timelineID, archiveID, revision string
	expiresAt                                 time.Time
	group                                     *groupZIPSelection // nil only for a full ZIP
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

// One live SQL snapshot; device revocation does not itself bump the timeline
// revision. Never hold this (or a page's) connection across a network write.
func (s *Store) zipIdentity(ctx context.Context, deviceID string, group *groupZIPSelection) (archive, revision string, err error) {
	// At issuance, bind the exact selection and issuer to the same revision.
	// Subsequent liveness checks need only the device and export stamp.
	complete := `1`
	args := []any{deviceID}
	if group != nil {
		where, params := group.filter(timelineID(ctx))
		complete = `(SELECT count(*) FROM messages m WHERE ` + where + `) = ?`
		args = append(args, params...)
		args = append(args, len(group.ids))
	}
	args = append(args, timelineID(ctx))
	var live, matched bool
	err = s.db.QueryRowContext(ctx, `SELECT archive_id, revision, EXISTS(SELECT 1 FROM devices WHERE id=?), `+complete+`
		FROM timelines WHERE id=?`, args...).Scan(&archive, &revision, &live, &matched)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return "", "", ErrTimelineNotFound
	case err != nil:
		return "", "", err
	case !live:
		return "", "", ErrUnauthorized
	case !matched:
		return "", "", ErrNotFound
	}
	return archive, revision, nil
}

func (g zipGrant) check(ctx context.Context, store *Store) error {
	a, r, err := store.zipIdentity(ctx, g.deviceID, nil)
	if err == nil && (a != g.archiveID || r != g.revision) {
		return errExportChanged
	}
	return err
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
	archive, revision, err := s.store.zipIdentity(r.Context(), deviceID, group)
	if errors.Is(err, ErrTimelineNotFound) {
		writeTimelineNotFound(w)
		return
	}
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
	if !validID(archive) || revision == "" {
		s.internalError(w, errors.New("invalid stored export identity"))
		return
	}
	ticket, hash, err := newDeviceToken()
	if err != nil {
		s.internalError(w, err)
		return
	}
	now := s.now()
	grant := zipGrant{
		deviceID: deviceID, timelineID: timelineID(r.Context()), archiveID: archive, revision: revision,
		expiresAt: now.Add(zipLinkLifetime), group: group,
	}
	if !s.zipLinks.issue(hash, grant, now) {
		writeError(w, http.StatusTooManyRequests, "export_busy", "too many outstanding ZIP links")
		return
	}
	writeJSON(w, http.StatusCreated, map[string]string{
		"url": "/api/v1/export/downloads/" + ticket, "expires_at": grant.expiresAt.UTC().Format(time.RFC3339Nano),
	})
}
