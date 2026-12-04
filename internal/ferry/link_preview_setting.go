package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
)

// Link previews are one switch for the whole server: a preview fetches links
// that any device sent, so no single device's preference may turn it on for
// the others. No row means off.
const linkPreviewSettingSchema = `
CREATE TABLE IF NOT EXISTS link_preview_settings (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    enabled INTEGER NOT NULL CHECK(enabled IN (0, 1))
);
`

type linkPreviewSetting struct {
	Enabled bool `json:"enabled"`
}

func (s *Store) linkPreviewsEnabled(ctx context.Context) (bool, error) {
	var enabled bool
	err := s.db.QueryRowContext(ctx, `SELECT enabled FROM link_preview_settings WHERE singleton = 1`).Scan(&enabled)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("read link preview setting: %w", err)
	}
	return enabled, nil
}

func (s *Store) setLinkPreviews(ctx context.Context, requesterID string, enabled bool) error {
	if !validID(requesterID) {
		return ErrUnauthorized
	}
	// The requester must still exist when the switch changes, as for the file limit.
	result, err := s.db.ExecContext(ctx, `INSERT INTO link_preview_settings (singleton, enabled)
		SELECT 1, ? WHERE EXISTS (SELECT 1 FROM devices WHERE id = ?)
		ON CONFLICT(singleton) DO UPDATE SET enabled = excluded.enabled`, enabled, requesterID)
	if err != nil {
		return fmt.Errorf("save link preview setting: %w", err)
	}
	if changed, err := result.RowsAffected(); err != nil || changed == 0 {
		return ErrUnauthorized
	}
	return nil
}

func (s *server) linkPreviewSettings(w http.ResponseWriter, r *http.Request) {
	enabled, err := s.store.linkPreviewsEnabled(r.Context())
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, linkPreviewSetting{Enabled: enabled})
}

func (s *server) updateLinkPreviewSettings(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var enabled *bool // JSON null must not silently read as off.
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 1024), map[string]func(*json.Decoder) error{
		"enabled": func(d *json.Decoder) error { return d.Decode(&enabled) },
	})
	if err != nil || enabled == nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected boolean enabled")
		return
	}
	switch err := s.store.setLinkPreviews(r.Context(), currentDevice(r).ID, *enabled); {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case err != nil:
		s.internalError(w, err)
	default:
		writeJSON(w, http.StatusOK, linkPreviewSetting{Enabled: *enabled})
	}
}
