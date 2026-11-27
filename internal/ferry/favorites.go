package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
)

// Keep the last explicit state, including unstars, so a returning client can
// catch up without replaying every click. Recall cascades away the record.
const favoritesSchema = `
CREATE TABLE IF NOT EXISTS message_favorites (
 sequence INTEGER PRIMARY KEY AUTOINCREMENT,
 message_id TEXT NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE,
 favorite INTEGER NOT NULL CHECK(favorite IN (0,1))
);
`

type favoriteChange struct {
	ID       string `json:"id"`
	Favorite bool   `json:"favorite"`
	Sequence int64  `json:"sequence"`
}

func (s *Store) setFavorite(ctx context.Context, deviceID, id string, value bool) (favoriteChange, error) {
	if !validID(id) {
		return favoriteChange{}, ErrNotFound
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return favoriteChange{}, err
	}
	defer tx.Rollback()
	// Start with a write. Idempotent replays (including unstar on a never-starred
	// message) do not allocate a version or invalidate in-flight exports.
	_, err = tx.ExecContext(ctx, `INSERT OR REPLACE INTO message_favorites (message_id,favorite)
 SELECT m.id,? FROM messages m JOIN devices d ON d.id=?
 LEFT JOIN message_favorites f ON f.message_id=m.id
 WHERE m.timeline_id=? AND m.id=? AND COALESCE(f.favorite,0) != ? AND NOT EXISTS
 (SELECT 1 FROM retractions r WHERE r.message_id=m.id)`, value, deviceID, timelineID(ctx), id, value)
	if err != nil {
		return favoriteChange{}, err
	}
	var authorized, available bool
	if err = tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id=?), EXISTS(SELECT 1 FROM timelines WHERE id=?)`,
		deviceID, timelineID(ctx)).Scan(&authorized, &available); err != nil {
		return favoriteChange{}, err
	}
	if !authorized {
		return favoriteChange{}, ErrUnauthorized
	}
	if !available {
		return favoriteChange{}, ErrTimelineNotFound
	}
	result := favoriteChange{ID: id}
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(f.sequence,0), COALESCE(f.favorite,0) FROM messages m
 LEFT JOIN message_favorites f ON f.message_id=m.id WHERE m.timeline_id=? AND m.id=? AND NOT EXISTS
 (SELECT 1 FROM retractions r WHERE r.message_id=m.id)`, timelineID(ctx), id).Scan(&result.Sequence, &result.Favorite)
	if errors.Is(err, sql.ErrNoRows) {
		return favoriteChange{}, ErrNotFound
	}
	if err != nil {
		return favoriteChange{}, err
	}
	return result, tx.Commit()
}

func (s *Store) favoriteChanges(ctx context.Context, after int64, limit int) ([]favoriteChange, int64, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT f.message_id,f.favorite,f.sequence FROM message_favorites f
 JOIN messages m ON m.id=f.message_id WHERE m.timeline_id=? AND f.sequence>?
 AND NOT EXISTS (SELECT 1 FROM retractions r WHERE r.message_id=f.message_id) ORDER BY f.sequence LIMIT ?`, timelineID(ctx), after, limit)
	if err != nil {
		return nil, after, err
	}
	defer rows.Close()
	changes := []favoriteChange{}
	for rows.Next() {
		var change favoriteChange
		if err := rows.Scan(&change.ID, &change.Favorite, &change.Sequence); err != nil {
			return nil, after, err
		}
		changes = append(changes, change)
		after = change.Sequence
	}
	return changes, after, rows.Err()
}

func (s *server) updateFavorite(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, 415, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var value *bool
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 1024), map[string]func(*json.Decoder) error{"favorite": func(d *json.Decoder) error { return d.Decode(&value) }})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, 413, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || value == nil {
		writeError(w, 400, "invalid_request", "expected a single boolean favorite field")
		return
	}
	change, err := s.store.setFavorite(r.Context(), currentDevice(r).ID, r.PathValue("message_id"), *value)
	switch {
	case errors.Is(err, ErrTimelineNotFound):
		writeTimelineNotFound(w)
	case errors.Is(err, ErrNotFound):
		writeError(w, 404, "not_found", "message was not found")
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case err != nil:
		s.internalError(w, err)
	default:
		writeJSON(w, 200, change)
	}
}
