package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	maxTimelineNameBytes = 64
	maxTimelines         = 64 // including Default
	timelineRecallBatch  = 128
)

var (
	errTimelineNameTaken = errors.New("a timeline with that name already exists")
	errTimelineLimit     = errors.New("the timeline limit has been reached")
	errTimelineDefault   = errors.New("the default timeline cannot be renamed or deleted")
	errTimelineProtected = errors.New("the managed AI timeline cannot be renamed or deleted")
	errTimelineChanged   = errors.New("the timeline changed; review it again before confirming")
	errTimelineCleanup   = errors.New("recalls were recorded but cleanup is incomplete")
)

type timelineEntry struct {
	ID               string `json:"id"`
	Name             string `json:"name"`
	Protected        bool   `json:"protected,omitempty"`
	RetentionSeconds int64  `json:"retention_seconds,omitempty"` // auto-cleanup age; omitted when off
}

type timelineInfo struct {
	timelineEntry
	Revision     string `json:"revision"`
	MessageCount int64  `json:"message_count"`
}

func (s *Store) timelineAvailable(ctx context.Context, id string) (bool, error) {
	if id != defaultTimelineID && !validID(id) {
		return false, nil
	}
	var available bool
	err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM timelines WHERE id=?)`, id).Scan(&available)
	return available, err
}

// Protection follows the bound ID, even while disabled. Only enumeration
// filters on enabled; detail and content access by ID are unchanged.
const catalogWithBinding = ` FROM timelines t LEFT JOIN ai_binding b ON b.timeline_id=t.id `

func (s *Store) catalogEntries(ctx context.Context) ([]timelineEntry, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT t.id,t.name,b.timeline_id IS NOT NULL,COALESCE(t.retention_seconds,0)`+catalogWithBinding+`
		WHERE b.timeline_id IS NULL OR b.enabled=1 ORDER BY (t.id=?) DESC, t.name COLLATE NOCASE, t.id`, defaultTimelineID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	entries := make([]timelineEntry, 0)
	for rows.Next() {
		var e timelineEntry
		if err := rows.Scan(&e.ID, &e.Name, &e.Protected, &e.RetentionSeconds); err != nil {
			return nil, err
		}
		entries = append(entries, e)
	}
	return entries, rows.Err()
}

func (s *Store) catalogDetail(ctx context.Context, id string) (timelineInfo, error) {
	var info timelineInfo
	err := s.db.QueryRowContext(ctx, `SELECT t.id,t.name,b.timeline_id IS NOT NULL,t.revision,
		(SELECT COUNT(*) FROM messages m WHERE m.timeline_id=t.id AND NOT EXISTS
		 (SELECT 1 FROM retractions r WHERE r.message_id=m.id AND r.timeline_id=t.id)),COALESCE(t.retention_seconds,0)`+catalogWithBinding+`WHERE t.id=?`, id).
		Scan(&info.ID, &info.Name, &info.Protected, &info.Revision, &info.MessageCount, &info.RetentionSeconds)
	if errors.Is(err, sql.ErrNoRows) {
		return info, ErrTimelineNotFound
	}
	if err == nil && !validID(info.Revision) {
		return timelineInfo{}, fmt.Errorf("stored timeline revision is invalid")
	}
	return info, err
}

// Acquire SQLite's writer reservation before reading the predicates for a
// later mutation, including filesystem operations that SQL cannot roll back.
// A plain BeginTx starts a deferred transaction (not BEGIN IMMEDIATE).
func (s *Store) beginCatalogWrite(ctx context.Context) (*sql.Tx, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE timelines SET name=name WHERE 0`); err != nil {
		tx.Rollback()
		return nil, err
	}
	return tx, nil
}

func requireCatalogWriter(ctx context.Context, tx *sql.Tx, deviceID string) error {
	var live bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id=?)`, deviceID).Scan(&live); err != nil {
		return err
	}
	if !live {
		return ErrUnauthorized
	}
	return nil
}

func normalizeTimelineName(name string) (string, error) {
	if !utf8.ValidString(name) || strings.ContainsFunc(name, unicode.IsControl) {
		return "", fmt.Errorf("%w: timeline name contains invalid characters", ErrInvalid)
	}
	name = strings.TrimSpace(name)
	if name == "" || len(name) > maxTimelineNameBytes {
		return "", fmt.Errorf("%w: timeline name must be 1 to %d UTF-8 bytes", ErrInvalid, maxTimelineNameBytes)
	}
	return name, nil
}

func (s *Store) addTimeline(ctx context.Context, deviceID, name string) (timelineEntry, error) {
	var entry timelineEntry
	name, err := normalizeTimelineName(name)
	if err != nil {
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
	entry, err = insertCatalogTimeline(ctx, tx, name, false)
	if err != nil {
		return timelineEntry{}, err
	}
	return entry, tx.Commit()
}

// allocateSuffix is used only to allocate a new managed room; never adopt one
// by its display name. Both catalog entrypoints hold SQLite's writer lock.
func insertCatalogTimeline(ctx context.Context, tx *sql.Tx, name string, allocateSuffix bool) (timelineEntry, error) {
	var entry timelineEntry
	// SQLite NOCASE is ASCII-only. The catalog is bounded and small enough
	// to check Unicode case folding without a second persisted name key.
	rows, err := tx.QueryContext(ctx, `SELECT name FROM timelines`)
	if err != nil {
		return entry, err
	}
	defer rows.Close()
	var names []string
	for rows.Next() {
		var existing string
		if err := rows.Scan(&existing); err != nil {
			return entry, err
		}
		names = append(names, existing)
	}
	if err := rows.Err(); err != nil {
		return entry, err
	}
	entry.Name = name
	for suffix := 2; slices.ContainsFunc(names, func(n string) bool { return strings.EqualFold(n, entry.Name) }); suffix++ {
		if !allocateSuffix {
			return entry, errTimelineNameTaken
		}
		entry.Name = fmt.Sprintf("%s (%d)", name, suffix)
	}
	if len(names) >= maxTimelines {
		return entry, errTimelineLimit
	}
	entry.ID, err = newID()
	if err == nil {
		_, err = tx.ExecContext(ctx, `INSERT INTO timelines(id,name,archive_id,revision)
			VALUES (?,?,lower(hex(randomblob(16))),lower(hex(randomblob(16))))`, entry.ID, entry.Name)
	}
	return entry, err
}

// Confirm and freeze the entire target set before touching any file. On
// delete the catalog row is the write gate: even a still-streaming upload
// must find that row when it tries to insert. Pending rows survive retirement.
func (s *Store) confirmTimelineRecall(ctx context.Context, deviceID, id, confirmation, revision string, remove bool) (count, cutoff int64, err error) {
	expected := "Delete all"
	if remove {
		expected = "Delete timeline"
	}
	if confirmation != expected || !validID(revision) {
		return 0, 0, fmt.Errorf("%w: expected the exact confirmation phrase and revision", ErrInvalid)
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return 0, 0, err
	}
	defer tx.Rollback()
	if err := requireCatalogWriter(ctx, tx, deviceID); err != nil {
		return 0, 0, err
	}
	var current string
	var managed bool
	err = tx.QueryRowContext(ctx, `SELECT t.revision,b.timeline_id IS NOT NULL`+catalogWithBinding+`WHERE t.id=?`, id).Scan(&current, &managed)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return 0, 0, ErrTimelineNotFound
	case err != nil:
		return 0, 0, err
	case remove && id == defaultTimelineID:
		return 0, 0, errTimelineDefault
	case remove && managed:
		return 0, 0, errTimelineProtected
	case revision != current:
		return 0, 0, errTimelineChanged
	}
	// Count live rows like the detail snapshot, but include prior pending
	// intents in the cleanup cutoff. A retry must not claim success merely
	// because an earlier attempt already captured all the live messages.
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FILTER (WHERE NOT EXISTS
		(SELECT 1 FROM retractions r WHERE r.message_id=m.id AND r.timeline_id=m.timeline_id)), COALESCE(MAX(m.sequence),0)
		FROM messages m WHERE m.timeline_id=?`, id).Scan(&count, &cutoff); err != nil {
		return 0, 0, err
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO retractions(message_id,timeline_id)
		SELECT id,timeline_id FROM messages WHERE timeline_id=? ON CONFLICT(message_id) DO NOTHING`, id)
	if err != nil {
		return 0, 0, err
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return 0, 0, err
	}
	if inserted != count {
		return 0, 0, fmt.Errorf("could not capture the complete scoped recall set")
	}
	// Fence the dispatcher in the clear-intent transaction, not later during
	// physical cleanup. Even an empty clear consumes the current generation.
	if managed {
		if _, err := tx.ExecContext(ctx, `UPDATE ai_binding SET generation=lower(hex(randomblob(16))), toggle_from=NULL WHERE timeline_id=?`, id); err != nil {
			return 0, 0, err
		}
	}
	var changed string
	if remove {
		err = tx.QueryRowContext(ctx, `DELETE FROM timelines WHERE id=? RETURNING id`, id).Scan(&changed)
	} else {
		// Even an empty clear consumes the revision shown in its dialog.
		err = tx.QueryRowContext(ctx, `UPDATE timelines SET revision=lower(hex(randomblob(16))) WHERE id=? RETURNING id`, id).Scan(&changed)
	}
	if err != nil {
		return 0, 0, err
	}
	return count, cutoff, tx.Commit()
}

// Only work through the captured high-water mark. A new send after a clear
// is not part of the operation, even if another device is now recalling it.
func (s *Store) drainTimelineRecall(ctx context.Context, id string, cutoff int64) error {
	for cutoff > 0 {
		rows, err := s.db.QueryContext(ctx, `SELECT id FROM messages WHERE timeline_id=? AND sequence<=? ORDER BY sequence LIMIT ?`, id, cutoff, timelineRecallBatch)
		if err != nil {
			return err
		}
		var ids []string
		for rows.Next() {
			var msgID string
			if err := rows.Scan(&msgID); err != nil {
				rows.Close()
				return err
			}
			ids = append(ids, msgID)
		}
		err = rows.Err()
		rows.Close()
		if err != nil || len(ids) == 0 {
			return err
		}
		if err := s.finishTimelineRetractions(ctx, id, ids); err != nil {
			return err
		}
	}
	return nil
}

func (s *Store) finishTimelineRetraction(ctx context.Context, scope, id string) error {
	return s.finishTimelineRetractions(ctx, scope, []string{id})
}

func (s *Store) finishTimelineRetractions(ctx context.Context, scope string, ids []string) error {
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	syncDir := false
	for _, id := range ids {
		file, err := s.finishPendingRecall(ctx, tx, scope, id)
		if err != nil {
			return fmt.Errorf("finish recall in timeline %q for message %q: %w", scope, id, err)
		}
		syncDir = syncDir || file
	}
	if syncDir {
		// Persist directory removals before a database commit can discard
		// their ownership evidence. Also sync on ENOENT (a retried unlink).
		dir, err := os.OpenFile(s.blobsDir, recallDirOpenFlags, 0)
		if err != nil {
			return err
		}
		if err := errors.Join(dir.Sync(), dir.Close()); err != nil {
			return err
		}
	}
	return tx.Commit()
}

func (s *Store) finishPendingRecall(ctx context.Context, tx *sql.Tx, scope, id string) (bool, error) {
	if !validID(id) {
		return false, fmt.Errorf("invalid retracted message id")
	}
	var done bool
	var kind, owner, blobName sql.NullString
	var size sql.NullInt64
	err := tx.QueryRowContext(ctx, `SELECT r.sequence IS NOT NULL,m.kind,m.timeline_id,m.blob_name,m.file_size FROM retractions r
		LEFT JOIN messages m ON m.id=r.message_id WHERE r.timeline_id=? AND r.message_id=?`, scope, id).
		Scan(&done, &kind, &owner, &blobName, &size)
	if errors.Is(err, sql.ErrNoRows) {
		return false, ErrNotFound
	}
	if err != nil {
		return false, err
	}
	if done && !owner.Valid {
		return false, nil // retry after commit; never unlink by a retired ID
	}
	if done || !owner.Valid || owner.String != scope {
		return false, fmt.Errorf("inconsistent retraction ownership")
	}
	file := kind.String == string(KindFile)
	if file && (blobName.String != id+".blob" || !size.Valid || size.Int64 < 0 || size.Int64 > MaxFileBytes) ||
		!file && (kind.String != string(KindText) || blobName.Valid || size.Valid) {
		return false, fmt.Errorf("inconsistent retraction blob metadata")
	}
	path := filepath.Join(s.blobsDir, id+".blob")
	info, err := os.Lstat(path)
	switch {
	case errors.Is(err, os.ErrNotExist): // already unlinked, or text
	case err != nil:
		return false, err
	case !file || !info.Mode().IsRegular() || info.Size() != size.Int64:
		return false, fmt.Errorf("unexpected entry at retracted blob path")
	default:
		if err := os.Remove(path); err != nil && !errors.Is(err, os.ErrNotExist) {
			return false, fmt.Errorf("unlink retracted blob: %w", err)
		}
	}
	var deletedID string
	if err := tx.QueryRowContext(ctx, `DELETE FROM messages WHERE timeline_id=? AND id=? RETURNING id`, scope, id).Scan(&deletedID); err != nil {
		return false, err
	}
	// Assign a globally increasing cursor only at physical completion: a
	// previously blocked recall must not land behind a peer's poll cursor.
	var sequence int64
	err = tx.QueryRowContext(ctx, `UPDATE retractions SET sequence=(SELECT COALESCE(MAX(sequence),0)+1 FROM retractions)
		WHERE timeline_id=? AND message_id=? AND sequence IS NULL RETURNING sequence`, scope, id).Scan(&sequence)
	return file, err
}

func (s *server) listTimelines(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	entries, err := s.store.catalogEntries(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string][]timelineEntry{"timelines": entries})
}

func (s *server) timelineDetail(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	info, err := s.store.catalogDetail(r.Context(), r.PathValue("timeline_id"))
	if err != nil {
		s.catalogError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, info)
}

func readCatalogRequest(w http.ResponseWriter, r *http.Request, fields map[string]*strictString) bool {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return false
	}
	decoders := make(map[string]func(*json.Decoder) error, len(fields))
	for key, dest := range fields {
		decoders[key] = func(d *json.Decoder) error { return d.Decode(dest) }
	}
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), decoders)
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return false
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected exactly the required JSON string fields")
		return false
	}
	return true
}

func (s *server) createTimeline(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	var name strictString
	if !readCatalogRequest(w, r, map[string]*strictString{"name": &name}) {
		return
	}
	entry, err := s.store.addTimeline(r.Context(), currentDevice(r).ID, string(name))
	if err != nil {
		s.catalogError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, entry)
}

func (s *server) clearTimeline(w http.ResponseWriter, r *http.Request) {
	s.recallTimeline(w, r, false)
}

func (s *server) deleteTimeline(w http.ResponseWriter, r *http.Request) {
	s.recallTimeline(w, r, true)
}

func (s *server) recallTimeline(w http.ResponseWriter, r *http.Request, remove bool) {
	w.Header().Set("Cache-Control", "no-store")
	var phrase, revision strictString
	if !readCatalogRequest(w, r, map[string]*strictString{"confirmation": &phrase, "revision": &revision}) {
		return
	}
	id := r.PathValue("timeline_id")
	count, cutoff, err := s.store.confirmTimelineRecall(r.Context(), currentDevice(r).ID, id, string(phrase), string(revision), remove)
	if err != nil {
		s.catalogError(w, err)
		return
	}
	// The user authorized this exact set at commit. A disconnect now is
	// not a cancellation of the durable recalls (nor is later revocation).
	if err := s.store.drainTimelineRecall(context.WithoutCancel(r.Context()), id, cutoff); err != nil {
		s.catalogError(w, fmt.Errorf("%w: %w", errTimelineCleanup, err))
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"id": id, "cleared": count})
}

func (s *server) catalogError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errTimelineCleanup):
		s.logger.Printf("timeline cleanup failed: %v", err)
		writeError(w, http.StatusInternalServerError, "timeline_cleanup_incomplete", "recalls were recorded but cleanup is incomplete; check server logs before restarting to resume")
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, ErrTimelineNotFound):
		writeTimelineNotFound(w)
	case errors.Is(err, errTimelineNameTaken):
		writeError(w, http.StatusConflict, "timeline_name_taken", err.Error())
	case errors.Is(err, errTimelineLimit):
		writeError(w, http.StatusConflict, "timeline_limit", err.Error())
	case errors.Is(err, errTimelineDefault):
		writeError(w, http.StatusConflict, "default_timeline", err.Error())
	case errors.Is(err, errTimelineProtected):
		writeError(w, http.StatusConflict, "timeline_protected", err.Error())
	case errors.Is(err, errTimelineChanged):
		writeError(w, http.StatusConflict, "timeline_changed", err.Error())
	default:
		s.domainError(w, err)
	}
}
