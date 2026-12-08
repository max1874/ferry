package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
)

const (
	MinImageBytes        int64 = 1 << 20
	DefaultMaxImageBytes int64 = 16 << 20
	MaxImageBytes        int64 = 64 << 20

	ImagePresentationImage = "image"
	ImagePresentationFile  = "file"
)

const imageLimitSchema = `
CREATE TABLE IF NOT EXISTS image_limit_settings (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    max_image_bytes INTEGER NOT NULL CHECK(max_image_bytes BETWEEN 1048576 AND 67108864)
);
`

// Evaluated in the message's writer transaction after its actual size is known.
// NULL preserves ordinary non-image files; existing rows are never reclassified.
const newImagePresentationSQL = `CASE WHEN substr(?, 1, 6) = 'image/' THEN
    CASE WHEN ? <= COALESCE((SELECT max_image_bytes FROM image_limit_settings WHERE singleton = 1), 16777216)
    THEN 'image' ELSE 'file' END ELSE NULL END`

var errImageLimitChanged = errors.New("maximum image size changed")

type imageLimitSetting struct {
	MaxImageBytes int64 `json:"max_image_bytes"`
}

func validFilePresentation(file FileInfo) bool {
	if file.Presentation == "" {
		return true // Legacy images keep their original preview policy.
	}
	if !strings.HasPrefix(file.MediaType, "image/") {
		return false
	}
	switch file.Presentation {
	case ImagePresentationImage:
		return file.Size >= 0 && file.Size <= MaxImageBytes
	case ImagePresentationFile:
		return true
	default:
		return false
	}
}

func validImageLimit(value int64) bool {
	return value >= MinImageBytes && value <= MaxImageBytes
}

func readImageLimit(ctx context.Context, db rowQuerier) (int64, error) {
	var value int64
	err := db.QueryRowContext(ctx, `SELECT max_image_bytes FROM image_limit_settings WHERE singleton = 1`).Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return DefaultMaxImageBytes, nil
	}
	if err != nil {
		return 0, fmt.Errorf("read maximum image size: %w", err)
	}
	if !validImageLimit(value) {
		return 0, fmt.Errorf("stored maximum image size is outside 1 to 64 MiB")
	}
	return value, nil
}

func (s *Store) maxImageBytes(ctx context.Context) (int64, error) {
	return readImageLimit(ctx, s.db)
}

func (s *Store) setMaxImageBytes(ctx context.Context, requesterID string, value, expected int64) (int64, error) {
	if !validID(requesterID) {
		return 0, ErrUnauthorized
	}
	if !validImageLimit(value) || !validImageLimit(expected) {
		return 0, fmt.Errorf("%w: maximum image size must be from 1 to 64 MiB", ErrInvalid)
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	var exists bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)`, requesterID).Scan(&exists); err != nil {
		return 0, err
	}
	if !exists {
		return 0, ErrUnauthorized
	}
	current, err := readImageLimit(ctx, tx)
	if err != nil {
		return 0, err
	}
	if current != expected {
		return 0, errImageLimitChanged
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO image_limit_settings(singleton, max_image_bytes) VALUES(1, ?)
		ON CONFLICT(singleton) DO UPDATE SET max_image_bytes = excluded.max_image_bytes`, value); err != nil {
		return 0, fmt.Errorf("save maximum image size: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	return value, nil
}

func (s *server) imageLimitSettings(w http.ResponseWriter, r *http.Request) {
	value, err := s.store.maxImageBytes(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, imageLimitSetting{MaxImageBytes: value})
}

func (s *server) updateImageLimitSettings(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var value, expected *int64
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), map[string]func(*json.Decoder) error{
		"max_image_bytes":          func(d *json.Decoder) error { return d.Decode(&value) },
		"expected_max_image_bytes": func(d *json.Decoder) error { return d.Decode(&expected) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || value == nil || expected == nil || !validImageLimit(*value) || !validImageLimit(*expected) {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected integer max_image_bytes and expected_max_image_bytes from 1 to 64 MiB")
		return
	}
	valueBytes, err := s.store.setMaxImageBytes(r.Context(), currentDevice(r).ID, *value, *expected)
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, errImageLimitChanged):
		writeError(w, http.StatusConflict, "image_limit_changed", "the maximum image size changed on another device; review the current value before saving")
	case err != nil:
		s.domainError(w, err)
	default:
		writeJSON(w, http.StatusOK, imageLimitSetting{MaxImageBytes: valueBytes})
	}
}
