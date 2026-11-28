package ferry

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

func (s *server) listIntegrations(w http.ResponseWriter, r *http.Request) {
	entries, err := s.store.listIntegrations(r.Context(), currentDevice(r).ID)
	if err != nil {
		s.integrationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string][]integrationMetadata{"tokens": entries})
}

func (s *server) createIntegration(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, 2048))
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "request body is too large")
		return
	}
	var name, timeline strictString
	scope := strictString("read")
	if err == nil {
		// decodeStrictObject requires every field in its schema. Accept just
		// these object shapes, with the same duplicate and Unicode checks.
		fields := map[string]func(*json.Decoder) error{"name": func(d *json.Decoder) error { return d.Decode(&name) }}
		err = decodeStrictObject(bytes.NewReader(body), fields)
		if err != nil {
			fields["scope"] = func(d *json.Decoder) error { return d.Decode(&scope) }
			err = decodeStrictObject(bytes.NewReader(body), fields)
		}
		if err != nil {
			fields["timeline_id"] = func(d *json.Decoder) error { return d.Decode(&timeline) }
			err = decodeStrictObject(bytes.NewReader(body), fields)
			if err == nil && string(scope) != aiBridgeScope {
				err = ErrInvalid
			}
		}
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected name, optional scope and a timeline_id only for ai_bridge")
		return
	}
	issued, err := s.store.issueIntegration(r.Context(), currentDevice(r).ID, string(name), string(scope), string(timeline))
	if err != nil {
		s.integrationError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, issued)
}

func integrationEmptyBody(w http.ResponseWriter, r *http.Request) bool {
	// Do not trust Content-Length: a chunked request may still have a body.
	_, err := io.CopyN(io.Discard, r.Body, 1)
	if err != io.EOF {
		writeError(w, http.StatusBadRequest, "invalid_request", "expected an empty request body")
		return false
	}
	return true
}

func (s *server) regenerateIntegration(w http.ResponseWriter, r *http.Request) {
	if !integrationEmptyBody(w, r) {
		return
	}
	issued, err := s.store.regenerateIntegration(r.Context(), currentDevice(r).ID, r.PathValue("integration_id"))
	if err != nil {
		s.integrationError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, issued)
}

func (s *server) revokeIntegration(w http.ResponseWriter, r *http.Request) {
	if !integrationEmptyBody(w, r) {
		return
	}
	if err := s.store.revokeIntegration(r.Context(), currentDevice(r).ID, r.PathValue("integration_id")); err != nil {
		s.integrationError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *server) integrationError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, ErrUnauthorized):
		s.unauthorized(w)
	case errors.Is(err, ErrNotFound):
		writeError(w, http.StatusNotFound, "not_found", "integration token was not found")
	case errors.Is(err, errIntegrationLimit):
		writeError(w, http.StatusConflict, "integration_limit", errIntegrationLimit.Error())
	case errors.Is(err, errBridgeExists):
		writeError(w, http.StatusConflict, "ai_bridge_exists", errBridgeExists.Error())
	default:
		s.aiGrantError(w, err)
	}
}
