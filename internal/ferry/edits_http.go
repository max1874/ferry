package ferry

import (
	"encoding/json"
	"errors"
	"net/http"
)

func (s *server) editText(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var text strictString
	var dismissed []string
	var expected *int64 // JSON null must not silently compare as zero.
	err := decodeStrictObjectOptional(http.MaxBytesReader(w, r.Body, maxJSONBody), map[string]func(*json.Decoder) error{
		"text":                   func(d *json.Decoder) error { return d.Decode(&text) },
		"expected_edit_sequence": func(d *json.Decoder) error { return d.Decode(&expected) },
		"dismissed_previews":     func(d *json.Decoder) error { return decodeDismissedPreviews(d, &dismissed) },
	}, map[string]bool{"dismissed_previews": true})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || expected == nil || *expected < 0 {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected text and a non-negative integer expected_edit_sequence")
		return
	}
	deviceID := currentDevice(r).ID
	message, err := s.store.editTextWithPreviews(r.Context(), deviceID, r.PathValue("message_id"), string(text), *expected, dismissed)
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "message was not found")
	case errors.Is(err, ErrEditConflict):
		writeError(w, http.StatusConflict, "edit_conflict", "message has a newer edit")
	case err != nil:
		s.domainError(w, err)
	default:
		message.IsCurrentDevice = message.SenderDeviceID == deviceID
		w.Header().Set("Cache-Control", "no-store")
		writeJSON(w, http.StatusOK, message)
	}
}
