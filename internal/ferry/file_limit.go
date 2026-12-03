package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/http"
	"strconv"
)

// The server-wide maximum file size. No row means DefaultMaxFileBytes, so an
// existing database starts at that limit until a device changes it.
// The upper bound is checked in Go, not in the table, so it can change later.
const fileLimitSchema = `
CREATE TABLE IF NOT EXISTS file_limit_settings (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    max_file_bytes INTEGER NOT NULL CHECK(max_file_bytes >= 1)
);
`

var errFileLimitChanged = errors.New("maximum file size changed")

type fileLimitSetting struct {
	MaxFileBytes int64 `json:"max_file_bytes"`
}

func validFileLimit(value int64) bool {
	return value >= 1 && value <= MaxFileBytes
}

func (s *Store) maxFileBytes(ctx context.Context) (int64, error) {
	return readFileLimit(ctx, s.db)
}

type rowQuerier interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}

func readFileLimit(ctx context.Context, db rowQuerier) (int64, error) {
	var value int64
	err := db.QueryRowContext(ctx, `SELECT max_file_bytes FROM file_limit_settings WHERE singleton = 1`).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return DefaultMaxFileBytes, nil
	}
	if err != nil {
		return 0, fmt.Errorf("read maximum file size: %w", err)
	}
	if !validFileLimit(value) {
		return 0, fmt.Errorf("stored maximum file size %d is outside 1 to %d bytes", value, MaxFileBytes)
	}
	return value, nil
}

// setMaxFileBytes changes the limit only if it still equals the value the
// requesting device showed, so two devices cannot silently overwrite each other.
func (s *Store) setMaxFileBytes(ctx context.Context, requesterID string, value, expected int64) (int64, error) {
	if !validID(requesterID) {
		return 0, ErrUnauthorized
	}
	if !validFileLimit(value) {
		return 0, fmt.Errorf("%w: maximum file size must be from 1 to %d bytes", ErrInvalid, MaxFileBytes)
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, fmt.Errorf("begin maximum file size update: %w", err)
	}
	defer tx.Rollback()
	var exists bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)`, requesterID).Scan(&exists); err != nil {
		return 0, fmt.Errorf("check maximum file size requester: %w", err)
	}
	if !exists {
		return 0, ErrUnauthorized
	}
	current, err := readFileLimit(ctx, tx)
	if err != nil {
		return 0, err
	}
	if current != expected {
		return 0, errFileLimitChanged
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO file_limit_settings (singleton, max_file_bytes) VALUES (1, ?)
		ON CONFLICT(singleton) DO UPDATE SET max_file_bytes = excluded.max_file_bytes`, value); err != nil {
		return 0, fmt.Errorf("save maximum file size: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return 0, fmt.Errorf("commit maximum file size: %w", err)
	}
	return value, nil
}

func (s *server) fileLimitSettings(w http.ResponseWriter, r *http.Request) {
	limit, err := s.store.maxFileBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, fileLimitSetting{MaxFileBytes: limit})
}

func (s *server) updateFileLimitSettings(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var value, expected *int64 // JSON null must not silently compare as zero.
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), map[string]func(*json.Decoder) error{
		"max_file_bytes":          func(d *json.Decoder) error { return d.Decode(&value) },
		"expected_max_file_bytes": func(d *json.Decoder) error { return d.Decode(&expected) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || value == nil || expected == nil || !validFileLimit(*value) || !validFileLimit(*expected) {
		writeError(w, http.StatusBadRequest, "invalid_request", fmt.Sprintf("expected integer max_file_bytes and expected_max_file_bytes, each from 1 to %d", MaxFileBytes))
		return
	}
	limit, err := s.store.setMaxFileBytes(r.Context(), currentDevice(r).ID, *value, *expected)
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, errFileLimitChanged):
		writeError(w, http.StatusConflict, "file_limit_changed", "the maximum file size changed on another device; review the current value before saving")
	case err != nil:
		s.domainError(w, err)
	default:
		writeJSON(w, http.StatusOK, fileLimitSetting{MaxFileBytes: limit})
	}
}

// fileTooLargeError names the limit in the units the apps show (1 KB =
// 1024 B) and in exact bytes, so a rejected sender knows what this server
// accepts. It is ErrTooLarge, so every route answers 413 payload_too_large.
type fileTooLargeError struct{ limit int64 }

func fileTooLarge(limit int64) error { return fileTooLargeError{limit} }

func (e fileTooLargeError) Is(target error) bool { return target == ErrTooLarge }

func (e fileTooLargeError) Error() string {
	return fmt.Sprintf("the file is larger than this server's maximum file size of %s (%d bytes)", formatFileLimit(e.limit), e.limit)
}

func formatFileLimit(limit int64) string {
	units := []string{"B", "KB", "MB", "GB"}
	unit := 0
	for unit < len(units)-1 && limit >= int64(1)<<(10*(unit+1)) {
		unit++
	}
	value := float64(limit) / float64(int64(1)<<(10*unit))
	return strconv.FormatFloat(math.Round(value*100)/100, 'f', -1, 64) + " " + units[unit]
}
