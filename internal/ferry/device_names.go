package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
)

// One optional display name per joined device. Historical messages keep their
// original connection name and resolve the current shared profile when read.
const deviceNamesSchema = `
CREATE TABLE IF NOT EXISTS device_names (
    device_id TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK(length(name) > 0)
);
`

func (s *Store) setDeviceName(ctx context.Context, deviceID, name string) error {
	result, err := s.db.ExecContext(ctx, `INSERT INTO device_names(device_id, name)
		SELECT id, ? FROM devices WHERE id = ?
		ON CONFLICT(device_id) DO UPDATE SET name = excluded.name`, name, deviceID)
	if err != nil {
		return fmt.Errorf("store device name: %w", err)
	}
	if count, err := result.RowsAffected(); err != nil {
		return fmt.Errorf("read device name result: %w", err)
	} else if count != 1 {
		return ErrUnauthorized
	}
	return nil
}

func (s *Store) deleteDeviceName(ctx context.Context, deviceID string) error {
	if _, err := s.db.ExecContext(ctx, `DELETE FROM device_names WHERE device_id = ?`, deviceID); err != nil {
		return fmt.Errorf("delete device name: %w", err)
	}
	return nil
}

func (s *Store) deviceName(ctx context.Context, deviceID string) (string, error) {
	var name string
	err := s.db.QueryRowContext(ctx, `SELECT name FROM device_names WHERE device_id = ?`, deviceID).Scan(&name)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", fmt.Errorf("read device name: %w", err)
	}
	return name, nil
}

// ownNameTarget admits a write only for the caller's own device id.
func ownNameTarget(w http.ResponseWriter, r *http.Request) (string, bool) {
	id := r.PathValue("device_id")
	if id != currentDevice(r).ID {
		writeError(w, http.StatusForbidden, "forbidden", "a device can change only its own name")
		return "", false
	}
	return id, true
}

func (s *server) putDeviceName(w http.ResponseWriter, r *http.Request) {
	id, ok := ownNameTarget(w, r)
	if !ok {
		return
	}
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var raw strictString
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, maxJSONBody), map[string]func(*json.Decoder) error{
		"name": func(decoder *json.Decoder) error { return decoder.Decode(&raw) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "request body must contain only name")
		return
	}
	name, err := normalizeNameField("name", string(raw))
	if err != nil {
		s.domainError(w, err)
		return
	}
	if err := s.store.setDeviceName(r.Context(), id, name); errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	} else if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"display_name": name})
}

func (s *server) deleteDeviceName(w http.ResponseWriter, r *http.Request) {
	id, ok := ownNameTarget(w, r)
	if !ok {
		return
	}
	if err := s.store.deleteDeviceName(r.Context(), id); err != nil {
		s.internalError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
