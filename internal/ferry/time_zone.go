package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
	_ "time/tzdata" // Validate IANA zones even in minimal server containers.
)

// This singleton affects display only. Message and device instants remain UTC.
// See docs/time-display.md for client scope and compatibility.
const timeZoneSchema = `
CREATE TABLE IF NOT EXISTS time_zone_settings (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    time_zone TEXT NOT NULL
);
`

const defaultTimeZone = "UTC"

var errTimeZoneChanged = errors.New("default time zone changed")

type timeZoneSetting struct {
	TimeZone string `json:"time_zone"`
}

func validTimeZone(value string) bool {
	if value == defaultTimeZone {
		return true
	}
	if len(value) > 255 || !strings.Contains(value, "/") || strings.TrimSpace(value) != value {
		return false
	}
	_, err := time.LoadLocation(value)
	return err == nil
}

func readTimeZone(ctx context.Context, db rowQuerier) (string, error) {
	var value string
	err := db.QueryRowContext(ctx, "SELECT time_zone FROM time_zone_settings WHERE singleton = 1").Scan(&value)
	if errors.Is(err, sql.ErrNoRows) {
		return defaultTimeZone, nil
	}
	if err != nil {
		return "", fmt.Errorf("read default time zone: %w", err)
	}
	if !validTimeZone(value) {
		return "", errors.New("stored default time zone is not a supported IANA identifier")
	}
	return value, nil
}

func (s *Store) timeZone(ctx context.Context) (string, error) {
	return readTimeZone(ctx, s.db)
}

func (s *Store) setTimeZone(ctx context.Context, requesterID, value, expected string) (string, error) {
	if !validID(requesterID) {
		return "", ErrUnauthorized
	}
	if !validTimeZone(value) || !validTimeZone(expected) {
		return "", fmt.Errorf("%w: expected UTC or an IANA time zone", ErrInvalid)
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	var exists bool
	if err := tx.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)", requesterID).Scan(&exists); err != nil {
		return "", err
	}
	if !exists {
		return "", ErrUnauthorized
	}
	current, err := readTimeZone(ctx, tx)
	if err != nil {
		return "", err
	}
	if current != expected {
		return "", errTimeZoneChanged
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO time_zone_settings(singleton, time_zone) VALUES(1, ?)
		ON CONFLICT(singleton) DO UPDATE SET time_zone = excluded.time_zone`, value); err != nil {
		return "", fmt.Errorf("save default time zone: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return "", err
	}
	return value, nil
}

func (s *server) timeZoneSettings(w http.ResponseWriter, r *http.Request) {
	value, err := s.store.timeZone(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, timeZoneSetting{TimeZone: value})
}

func (s *server) updateTimeZoneSettings(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var value, expected *string
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 2048), map[string]func(*json.Decoder) error{
		"time_zone":          func(d *json.Decoder) error { return d.Decode(&value) },
		"expected_time_zone": func(d *json.Decoder) error { return d.Decode(&expected) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || value == nil || expected == nil || !validTimeZone(*value) || !validTimeZone(*expected) {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected time_zone and expected_time_zone as UTC or IANA time zone identifiers")
		return
	}
	saved, err := s.store.setTimeZone(r.Context(), currentDevice(r).ID, *value, *expected)
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, errTimeZoneChanged):
		writeError(w, http.StatusConflict, "time_zone_changed", "the default time zone changed on another device; review the current value before saving")
	case err != nil:
		s.domainError(w, err)
	default:
		writeJSON(w, http.StatusOK, timeZoneSetting{TimeZone: saved})
	}
}
