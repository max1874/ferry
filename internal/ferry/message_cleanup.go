package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"time"
)

// Message expiry and timeline auto-cleanup share one duration range and one
// removal path: the durable recall intents of an ordinary recall.
const (
	minCleanupSeconds = 60
	maxCleanupSeconds = 365 * 24 * 60 * 60
	sweepInterval     = 10 * time.Second
	sweepBatch        = 128
	expiresAtLayout   = "2006-01-02T15:04:05Z" // fixed width: compared as TEXT
	createdCutoff     = "2006-01-02T15:04:05"  // a whole-second prefix of created_at
)

// expires_at has a fixed width so SQL can compare it as text. created_at is
// variable-width RFC 3339 nanoseconds; only its whole-second prefix orders as
// text, so the auto-cleanup cutoff is compared against that prefix.
const messageCleanupSchema = `
CREATE INDEX IF NOT EXISTS messages_live_expiry ON messages(expires_at)
    WHERE expires_at IS NOT NULL AND history_starred IS NOT NULL;
CREATE INDEX IF NOT EXISTS messages_live_created ON messages(timeline_id, created_at)
    WHERE history_starred IS NOT NULL;`

func migrateMessageCleanup(ctx context.Context, tx *sql.Tx) error {
	exists, err := columnExists(ctx, tx, "timelines", "retention_seconds")
	if err != nil {
		return err
	}
	if !exists {
		if _, err := tx.ExecContext(ctx, fmt.Sprintf(`ALTER TABLE timelines ADD COLUMN retention_seconds INTEGER
			CHECK(retention_seconds IS NULL OR (typeof(retention_seconds) = 'integer' AND retention_seconds BETWEEN %d AND %d))`,
			minCleanupSeconds, maxCleanupSeconds)); err != nil {
			return fmt.Errorf("add timelines.retention_seconds: %w", err)
		}
	}
	if _, err := tx.ExecContext(ctx, messageCleanupSchema); err != nil {
		return fmt.Errorf("install message cleanup indexes: %w", err)
	}
	return nil
}

func validCleanupSeconds(seconds int64) bool {
	return seconds >= minCleanupSeconds && seconds <= maxCleanupSeconds
}

// Round up to the stored whole second: a message never leaves before the
// requested lifetime has passed.
func expiresAtFor(created time.Time, seconds int64) string {
	if seconds == 0 {
		return ""
	}
	expires := created.UTC().Add(time.Duration(seconds) * time.Second)
	if truncated := expires.Truncate(time.Second); !truncated.Equal(expires) {
		expires = truncated.Add(time.Second)
	}
	return expires.Format(expiresAtLayout)
}

var expiresInHeaderValue = regexp.MustCompile(`^[1-9][0-9]{0,8}$`)

// A JSON integer; null, fractions, exponents and strings are rejected.
func decodeExpiresIn(d *json.Decoder, dest *int64) error {
	var seconds *int64
	if err := d.Decode(&seconds); err != nil {
		return err
	}
	if seconds == nil || !validCleanupSeconds(*seconds) {
		return fmt.Errorf("%w: expires_in must be an integer from %d to %d", ErrInvalid, minCleanupSeconds, maxCleanupSeconds)
	}
	*dest = *seconds
	return nil
}

// One plain decimal integer: no sign, spaces, leading zeros or list syntax.
func parseExpiresInHeader(r *http.Request) (int64, error) {
	values := r.Header.Values("X-Ferry-Expires-In")
	if len(values) == 0 {
		return 0, nil
	}
	if len(values) != 1 || !expiresInHeaderValue.MatchString(values[0]) {
		return 0, ErrInvalid
	}
	seconds, err := strconv.ParseInt(values[0], 10, 64)
	if err != nil || !validCleanupSeconds(seconds) {
		return 0, ErrInvalid
	}
	return seconds, nil
}

type expiresAtScanner struct{ m *Message }

func (s expiresAtScanner) Scan(src any) error {
	var value string
	switch v := src.(type) {
	case nil:
		return nil
	case string:
		value = v
	case []byte:
		value = string(v)
	default:
		return errors.New("stored expiry is invalid")
	}
	parsed, err := time.Parse(expiresAtLayout, value)
	if err != nil || parsed.Format(expiresAtLayout) != value {
		return errors.New("stored expiry is not canonical UTC RFC 3339")
	}
	s.m.ExpiresAt = value
	return nil
}

func retentionCutoff(now time.Time, seconds int64) string {
	return now.UTC().Add(-time.Duration(seconds) * time.Second).Truncate(time.Second).Format(createdCutoff)
}

// RunSweeper removes expired messages and messages older than their
// timeline's auto-cleanup age, at start and then every 10 seconds, until ctx
// is done. Removal uses the recall intents and cleanup of an ordinary recall.
func (s *Store) RunSweeper(ctx context.Context, logger *log.Logger) {
	s.runSweeper(ctx, logger, time.Now, sweepInterval)
}

func (s *Store) runSweeper(ctx context.Context, logger *log.Logger, now func() time.Time, interval time.Duration) {
	if logger == nil {
		logger = log.Default()
	}
	var nextPreviewSweep time.Time
	timer := time.NewTimer(0)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		at := now()
		if _, err := s.sweep(ctx, at); err != nil && ctx.Err() == nil {
			logger.Printf("message cleanup failed: %v", err)
		}
		if !at.Before(nextPreviewSweep) {
			if err := s.pruneImagePreviews(ctx, at); err != nil && ctx.Err() == nil {
				logger.Printf("image preview cleanup failed: %v", err)
			}
			nextPreviewSweep = at.Add(time.Hour)
		}
		// Its own record keeps this to once a month; asking each round costs one indexed read.
		if removed, err := s.removeStaleDevices(ctx, at); err != nil && ctx.Err() == nil {
			logger.Printf("device cleanup failed: %v", err)
		} else if removed > 0 {
			logger.Printf("device cleanup: removed %d device(s) not seen for six months", removed)
		}
		// Wait a full interval after each round, however long it took.
		timer.Reset(interval)
	}
}

type recallGroup struct {
	scope string
	ids   []string
}

// sweep records and completes the recalls due at now, in batches, until none
// remain. It then resumes any recall intents left pending by an earlier
// failure; completing an intent is idempotent, including under a concurrent
// manual recall or clear of the same message.
func (s *Store) sweep(ctx context.Context, now time.Time) (int, error) {
	total := 0
	for {
		groups, claimed, err := s.claimDueMessages(ctx, now, sweepBatch)
		if err != nil {
			return total, err
		}
		for _, group := range groups {
			if err := s.finishTimelineRetractions(ctx, group.scope, group.ids); err != nil {
				return total, err
			}
		}
		total += claimed
		if claimed < sweepBatch {
			break
		}
		if err := ctx.Err(); err != nil {
			return total, err
		}
	}
	return total, s.cleanupRetractions(ctx)
}

// System path: no device requester, never reachable from HTTP. The intents
// are committed together; one hides each row and cascades its favorite and
// tag state exactly like a device's recall.
func (s *Store) claimDueMessages(ctx context.Context, now time.Time, limit int) ([]recallGroup, int, error) {
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return nil, 0, err
	}
	defer tx.Rollback()
	type due struct{ id, scope string }
	var found []due
	seen := map[string]bool{}
	collect := func(query string, args ...any) error {
		rows, err := tx.QueryContext(ctx, query, args...)
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			var d due
			if err := rows.Scan(&d.id, &d.scope); err != nil {
				return err
			}
			if !seen[d.id] && len(found) < limit {
				seen[d.id] = true
				found = append(found, d)
			}
		}
		return rows.Err()
	}
	if err := collect(`SELECT m.id,m.timeline_id FROM messages m JOIN timelines t ON t.id=m.timeline_id
		WHERE m.expires_at IS NOT NULL AND m.history_starred IS NOT NULL AND m.expires_at<=?
		ORDER BY m.expires_at, m.sequence LIMIT ?`, now.UTC().Truncate(time.Second).Format(expiresAtLayout), limit); err != nil {
		return nil, 0, err
	}
	type retention struct {
		id      string
		seconds int64
	}
	var retained []retention
	if len(found) < limit {
		rows, err := tx.QueryContext(ctx, `SELECT id,retention_seconds FROM timelines WHERE retention_seconds IS NOT NULL ORDER BY id`)
		if err != nil {
			return nil, 0, err
		}
		for rows.Next() {
			var r retention
			if err := rows.Scan(&r.id, &r.seconds); err != nil {
				rows.Close()
				return nil, 0, err
			}
			retained = append(retained, r)
		}
		err = rows.Err()
		rows.Close()
		if err != nil {
			return nil, 0, err
		}
	}
	for _, r := range retained {
		if len(found) >= limit {
			break
		}
		if err := collect(`SELECT m.id,m.timeline_id FROM messages m WHERE m.timeline_id=? AND m.history_starred IS NOT NULL
			AND m.created_at<? ORDER BY m.created_at, m.sequence LIMIT ?`, r.id, retentionCutoff(now, r.seconds), limit); err != nil {
			return nil, 0, err
		}
	}
	var groups []recallGroup
	index := map[string]int{}
	for _, d := range found {
		result, err := tx.ExecContext(ctx, `INSERT INTO retractions(message_id,timeline_id) VALUES (?,?) ON CONFLICT(message_id) DO NOTHING`, d.id, d.scope)
		if err != nil {
			return nil, 0, err
		}
		if inserted, err := result.RowsAffected(); err != nil || inserted != 1 {
			return nil, 0, fmt.Errorf("could not record the recall of due message %q: %v", d.id, err)
		}
		i, ok := index[d.scope]
		if !ok {
			i = len(groups)
			index[d.scope] = i
			groups = append(groups, recallGroup{scope: d.scope})
		}
		groups[i].ids = append(groups[i].ids, d.id)
	}
	if len(found) == 0 {
		return nil, 0, nil
	}
	return groups, len(found), tx.Commit()
}

type retentionSetting struct {
	RetentionSeconds int64  `json:"retention_seconds"`
	Affected         *int64 `json:"affected,omitempty"`
}

func (s *Store) retention(ctx context.Context, id string, preview int64, now time.Time) (retentionSetting, error) {
	var setting retentionSetting
	if id != defaultTimelineID && !validID(id) {
		return setting, ErrTimelineNotFound
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return setting, err
	}
	defer tx.Rollback()
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(retention_seconds,0) FROM timelines WHERE id=?`, id).Scan(&setting.RetentionSeconds)
	if errors.Is(err, sql.ErrNoRows) {
		return setting, ErrTimelineNotFound
	}
	if err != nil {
		return setting, err
	}
	if preview != 0 {
		var affected int64
		// The sweeper's own predicate, so the preview counts what it removes.
		if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM messages m WHERE m.timeline_id=? AND m.history_starred IS NOT NULL AND m.created_at<?`,
			id, retentionCutoff(now, preview)).Scan(&affected); err != nil {
			return setting, err
		}
		setting.Affected = &affected
	}
	return setting, tx.Commit()
}

func (s *Store) setRetention(ctx context.Context, deviceID, id string, seconds, expected int64) (retentionSetting, error) {
	if id != defaultTimelineID && !validID(id) {
		return retentionSetting{}, ErrTimelineNotFound
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return retentionSetting{}, err
	}
	defer tx.Rollback()
	if err := requireCatalogWriter(ctx, tx, deviceID); err != nil {
		return retentionSetting{}, err
	}
	var current int64
	err = tx.QueryRowContext(ctx, `SELECT COALESCE(retention_seconds,0) FROM timelines WHERE id=?`, id).Scan(&current)
	switch {
	case errors.Is(err, sql.ErrNoRows):
		return retentionSetting{}, ErrTimelineNotFound
	case err != nil:
		return retentionSetting{}, err
	case current != expected:
		return retentionSetting{}, errTimelineChanged
	}
	if _, err := tx.ExecContext(ctx, `UPDATE timelines SET retention_seconds=NULLIF(?,0) WHERE id=?`, seconds, id); err != nil {
		return retentionSetting{}, err
	}
	return retentionSetting{RetentionSeconds: seconds}, tx.Commit()
}

func (s *server) timelineRetention(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	q, err := url.ParseQuery(r.URL.RawQuery)
	var preview int64
	for key, values := range q {
		if err == nil && (key != "seconds" || len(values) != 1) {
			err = errors.New("unexpected parameter")
		}
	}
	if err == nil && q.Has("seconds") {
		preview, err = strconv.ParseInt(q.Get("seconds"), 10, 64)
		if err == nil && (!validCleanupSeconds(preview) || strconv.FormatInt(preview, 10) != q.Get("seconds")) {
			err = errors.New("out of range")
		}
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", fmt.Sprintf("expected only seconds, once, an integer from %d to %d", minCleanupSeconds, maxCleanupSeconds))
		return
	}
	setting, err := s.store.retention(r.Context(), r.PathValue("timeline_id"), preview, s.now())
	if err != nil {
		s.catalogError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, setting)
}

func (s *server) updateTimelineRetention(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var seconds, expected *int64 // JSON null must not silently compare as zero.
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), map[string]func(*json.Decoder) error{
		"seconds":          func(d *json.Decoder) error { return d.Decode(&seconds) },
		"expected_seconds": func(d *json.Decoder) error { return d.Decode(&expected) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	valid := func(v *int64) bool { return v != nil && (*v == 0 || validCleanupSeconds(*v)) }
	if err != nil || !valid(seconds) || !valid(expected) {
		writeError(w, http.StatusBadRequest, "invalid_request", fmt.Sprintf("expected integer seconds and expected_seconds, each 0 or %d to %d", minCleanupSeconds, maxCleanupSeconds))
		return
	}
	setting, err := s.store.setRetention(r.Context(), currentDevice(r).ID, r.PathValue("timeline_id"), *seconds, *expected)
	if errors.Is(err, errTimelineChanged) {
		writeError(w, http.StatusConflict, "timeline_changed", "auto-cleanup changed; review the current setting before saving")
		return
	}
	if err != nil {
		s.catalogError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, setting)
}
