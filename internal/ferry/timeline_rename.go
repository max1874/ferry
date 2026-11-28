package ferry

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"strings"
)

// SQLite NOCASE is ASCII-only. Exclude just this timeline so case-only
// renames succeed, but no other entry (including Default) can be shadowed.
func checkRenameCollision(ctx context.Context, tx *sql.Tx, name, exceptID string) error {
	rows, err := tx.QueryContext(ctx, `SELECT name FROM timelines WHERE id<>?`, exceptID)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var existing string
		if err := rows.Scan(&existing); err != nil {
			return err
		}
		if strings.EqualFold(name, existing) {
			return errTimelineNameTaken
		}
	}
	return rows.Err()
}

func (s *Store) renameTimeline(ctx context.Context, deviceID, id, name, expectedName string) (timelineEntry, error) {
	var entry timelineEntry
	name, err := normalizeTimelineName(name)
	if err != nil {
		return entry, err
	}
	if _, err := normalizeTimelineName(expectedName); err != nil {
		return entry, err
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return entry, err
	}
	defer tx.Rollback()
	if err := requireCatalogWriter(ctx, tx, deviceID); err != nil {
		return entry, err
	}
	err = tx.QueryRowContext(ctx, `SELECT t.id,t.name,b.timeline_id IS NOT NULL,COALESCE(t.retention_seconds,0)`+catalogWithBinding+`WHERE t.id=?`, id).
		Scan(&entry.ID, &entry.Name, &entry.Protected, &entry.RetentionSeconds)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return timelineEntry{}, ErrTimelineNotFound
	case err != nil:
		return timelineEntry{}, err
	case id == defaultTimelineID:
		return timelineEntry{}, errTimelineDefault
	case entry.Protected:
		return timelineEntry{}, errTimelineProtected
	case entry.Name != expectedName: // the exact name observed, not its folded or trimmed form
		return timelineEntry{}, errTimelineChanged
	case entry.Name == name:
		return entry, nil // nothing to write; retain the revision
	}
	if err := checkRenameCollision(ctx, tx, name, id); err != nil {
		return timelineEntry{}, err
	}
	err = tx.QueryRowContext(ctx, `UPDATE timelines SET name=?, revision=lower(hex(randomblob(16))) WHERE id=? RETURNING id,name`, name, id).Scan(&entry.ID, &entry.Name)
	if err != nil {
		return timelineEntry{}, err
	}
	return entry, tx.Commit()
}

func (s *server) renameTimeline(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var name, expectedName strictString
	if !readCatalogRequest(w, r, map[string]*strictString{"name": &name, "expected_name": &expectedName}) {
		return
	}
	entry, err := s.store.renameTimeline(r.Context(), currentDevice(r).ID, r.PathValue("timeline_id"), string(name), string(expectedName))
	if err != nil {
		s.catalogError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, entry)
}
