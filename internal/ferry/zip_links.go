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

// The sequence bound keeps later sends out of an issued archive. Full exports
// also pin edits, stars and live membership; group exports pin just their IDs.
type zipGrant struct {
	deviceID, timelineID, archiveID string
	// The last successfully checked content revision. lookup returns a value,
	// so each download and each of its streaming loops owns its own cache.
	revision                    string
	last, edits, stars, members int64
	expiresAt                   time.Time
	group                       *groupZIPSelection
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

// One statement binds identity, selection and cursors to the same snapshot.
func (s *Store) zipIdentity(ctx context.Context, deviceID string, group *groupZIPSelection) (g zipGrant, err error) {
	complete := "1"
	args := []any{deviceID}
	if group != nil {
		where, params := group.filter(timelineID(ctx))
		complete = "(SELECT count(*) FROM messages m WHERE " + where + ") = ?"
		args = append(args, params...)
		args = append(args, len(group.ids))
	}
	args = append(args, timelineID(ctx))
	var live, matched bool
	err = s.db.QueryRowContext(ctx, `SELECT archive_id, revision, EXISTS(SELECT 1 FROM devices WHERE id=?), `+complete+`,
        message_cursor, edit_cursor, favorite_cursor,
        (SELECT count(*) FROM messages m INDEXED BY history_live_sequence
            WHERE m.timeline_id=t.id AND m.history_starred IS NOT NULL)
        FROM timelines t WHERE id=?`, args...).Scan(&g.archiveID, &g.revision, &live, &matched, &g.last, &g.edits, &g.stars, &g.members)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return zipGrant{}, ErrTimelineNotFound
	case err != nil:
		return zipGrant{}, err
	case !live:
		return zipGrant{}, ErrUnauthorized
	case !matched:
		return zipGrant{}, ErrNotFound
	}
	g.deviceID, g.timelineID, g.group = deviceID, timelineID(ctx), group
	return g, nil
}

func (g *zipGrant) check(ctx context.Context, store *Store) error {
	// Membership also catches a recall after its bytes were already streamed.
	// No source rows can be added below last; removing any covered row changes
	// this count. The covering history index avoids reading message bodies.
	predicate := `(SELECT count(*) FROM messages m INDEXED BY history_live_sequence
        WHERE m.timeline_id=? AND m.sequence<=? AND m.history_starred IS NOT NULL) != ?`
	args := []any{g.deviceID, g.revision, g.timelineID, g.last, g.members}
	if g.group != nil {
		where, params := g.group.filter(g.timelineID)
		predicate = "(SELECT count(*) FROM messages m WHERE " + where + ") != ?"
		args = append([]any{g.deviceID, g.revision}, params...)
		args = append(args, len(g.group.ids))
	} else {
		predicate += ` OR EXISTS(SELECT 1 FROM message_edits e JOIN messages m ON m.id=e.message_id
            WHERE m.timeline_id=? AND e.sequence>? AND m.sequence<=?)
            OR EXISTS(SELECT 1 FROM message_favorites f JOIN messages m ON m.id=f.message_id
            WHERE m.timeline_id=? AND f.sequence>? AND m.sequence<=?)`
		args = append(args, g.timelineID, g.edits, g.last, g.timelineID, g.stars, g.last)
	}
	args = append(args, g.timelineID)
	var archive, revision string
	var live, changed bool
	// Every content mutation advances the timeline revision, including a
	// recall intent before unlink. SQLite evaluates only the selected CASE
	// branch: a steady transfer need not recount the whole snapshot per file.
	// Identity and issuer liveness are still checked on every call.
	err := store.db.QueryRowContext(ctx, "SELECT archive_id, revision, EXISTS(SELECT 1 FROM devices WHERE id=?), "+
		"CASE WHEN revision=? THEN 0 ELSE ("+predicate+") END FROM timelines WHERE id=?", args...).
		Scan(&archive, &revision, &live, &changed)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return ErrTimelineNotFound
	case err != nil:
		return err
	case !live:
		return ErrUnauthorized
	case changed || archive != g.archiveID:
		return errExportChanged
	}
	// Cache only a successful snapshot, never one rejected for changed data.
	g.revision = revision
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
	if !validID(grant.archiveID) || !validID(grant.revision) {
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
