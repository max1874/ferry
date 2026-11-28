package ferry

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"io"
	"net/http"
)

type aiFields = map[string]func(*json.Decoder) error

func aiString(dst *string) func(*json.Decoder) error {
	return func(d *json.Decoder) error { var s strictString; err := d.Decode(&s); *dst = string(s); return err }
}
func aiValue[T any](dst *T) func(*json.Decoder) error {
	return func(d *json.Decoder) error {
		var p *T
		if err := d.Decode(&p); err != nil {
			return err
		}
		if p == nil {
			return ErrInvalid
		}
		*dst = *p
		return nil
	}
}

// Discover optional keys on a bounded body, then use Ferry's strict decoder
// to check exact spelling, duplicates (including escaped keys) and Unicode.
func aiRead(w http.ResponseWriter, r *http.Request, required, optional aiFields) bool {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, 415, "unsupported_media_type", "Content-Type must be application/json")
		return false
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxJSONBody))
	var size *http.MaxBytesError
	if errors.As(err, &size) {
		writeError(w, 413, "payload_too_large", "request body is too large")
		return false
	}
	if err == nil && len(optional) > 0 {
		var keys map[string]json.RawMessage
		err = json.Unmarshal(raw, &keys)
		for k, decode := range optional {
			if _, ok := keys[k]; ok {
				required[k] = decode
			}
		}
	}
	if err == nil {
		err = decodeStrictObject(bytes.NewReader(raw), required)
	}
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid local AI request fields")
		return false
	}
	return true
}

func (s *server) aiJobError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errAIStale):
		writeError(w, 409, "ai_stale", err.Error())
	case errors.Is(err, errAIOffline):
		writeError(w, 409, "ai_offline", err.Error())
	case errors.Is(err, errAISessionBusy):
		writeError(w, 409, "ai_session_busy", err.Error())
	case errors.Is(err, errAICapacity):
		writeError(w, 429, "ai_capacity", err.Error())
	case errors.Is(err, sql.ErrNoRows):
		writeError(w, 404, "not_found", "interaction was not found")
	case errors.Is(err, ErrInvalid), errors.Is(err, ErrTooLarge):
		s.domainError(w, err)
	default:
		s.aiGrantError(w, err)
	}
}

// The middleware's initial principal check is not publication authority. Hold
// the database writer reservation from live grant verification through commit.
func (s *server) aiWrite(w http.ResponseWriter, r *http.Request, bridge bool, work func(context.Context, *sql.Tx, string, string) (any, int, error)) {
	ctx := r.Context()
	tx, err := s.store.beginCatalogWrite(ctx)
	if err != nil {
		s.internalError(w, err)
		return
	}
	defer tx.Rollback()
	timeline := timelineID(ctx)
	var generation string
	if bridge {
		timeline, generation, err = s.store.aiConnectorGrant(ctx, tx)
	} else {
		generation, err = s.store.aiOperatorGrant(ctx, tx, timeline)
	}
	if err == nil {
		err = aiSweep(ctx, tx, generation)
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	// A refused request must not roll back timeout fencing. Conversely, a
	// late refusal (e.g. menu capacity after a source insert) must not commit
	// partial work. Only keep the sweep when rejecting a domain predicate.
	if _, err = tx.ExecContext(ctx, `SAVEPOINT ai_request`); err != nil {
		s.internalError(w, err)
		return
	}
	body, status, err := work(ctx, tx, timeline, generation)
	if err == nil {
		err = tx.Commit()
	} else if errors.Is(err, errAIStale) || errors.Is(err, errAIOffline) || errors.Is(err, errAICapacity) || errors.Is(err, errAISessionBusy) {
		if _, rollbackErr := tx.ExecContext(ctx, `ROLLBACK TO ai_request`); rollbackErr != nil {
			err = rollbackErr
		} else if commitErr := tx.Commit(); commitErr != nil {
			err = commitErr
		}
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, status, body)
}
func (s *server) aiInvoke(w http.ResponseWriter, r *http.Request) {
	var q aiInvocation
	// Distinguish a forbidden empty field from its absence.
	var text, callback *strictString
	if !aiRead(w, r, aiFields{"id": aiString(&q.ID), "kind": aiString(&q.Kind), "revision": aiString(&q.Revision)}, aiFields{"text": func(d *json.Decoder) error { text = new(strictString); return d.Decode(text) }, "callback_data": func(d *json.Decoder) error { callback = new(strictString); return d.Decode(callback) }}) {
		return
	}
	if (text != nil) == (callback != nil) || ((q.Kind == "action") != (callback != nil)) {
		s.domainError(w, ErrInvalid)
		return
	}
	if text != nil {
		q.Text = string(*text)
	} else {
		q.Callback = string(*callback)
	}
	if err := q.validate(); err != nil {
		s.domainError(w, err)
		return
	}
	s.aiWrite(w, r, false, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		receipt, newJob, err := s.store.aiAdmit(ctx, tx, currentDevice(r), timeline, generation, q)
		if newJob {
			return receipt, 201, err
		}
		return receipt, 200, err
	})
}
func (s *server) aiReceipt(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if !validID(id) {
		s.aiJobError(w, sql.ErrNoRows)
		return
	}
	ctx := r.Context()
	tx, err := s.store.beginCatalogWrite(ctx)
	if err != nil {
		s.internalError(w, err)
		return
	}
	defer tx.Rollback()
	if err = s.store.requireAIOperator(ctx, tx); err != nil {
		s.aiJobError(w, err)
		return
	}
	var receipt aiReceiptValue
	var generation string
	err = tx.QueryRowContext(ctx, `SELECT generation FROM ai_jobs WHERE timeline=? AND owner=? AND id=?`, timelineID(ctx), currentDevice(r).ID, id).Scan(&generation)
	if err == nil {
		err = aiSweep(ctx, tx, generation)
	}
	if err == nil {
		err = tx.QueryRowContext(ctx, `SELECT id,state FROM ai_jobs WHERE id=?`, id).Scan(&receipt.ID, &receipt.State)
	}
	if err == nil {
		err = tx.Commit()
	}
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, 200, receipt)
}
func (s *server) aiClaim(w http.ResponseWriter, r *http.Request) {
	var client string
	var busy bool
	version := 1
	if !aiRead(w, r, aiFields{"client_id": aiString(&client), "busy": aiValue(&busy)}, aiFields{"controls_version": aiValue(&version)}) {
		return
	}
	if !validID(client) || (version != 1 && version != 2) {
		s.domainError(w, ErrInvalid)
		return
	}
	s.aiWrite(w, r, true, func(ctx context.Context, tx *sql.Tx, _, generation string) (any, int, error) {
		reply, err := s.store.aiNext(ctx, tx, generation, client, busy, version)
		return reply, 200, err
	})
}
func (s *server) aiResult(w http.ResponseWriter, r *http.Request) {
	var p aiPublication
	if !aiRead(w, r, aiFields{"client_id": aiString(&p.Client), "generation": aiString(&p.Generation), "id": aiString(&p.ID), "lease": aiString(&p.Lease), "text": aiString(&p.Text)}, aiFields{"inline_keyboard": aiValue(&p.Keyboard), "error": aiValue(&p.Error)}) {
		return
	}
	if !validID(p.Client) || !validID(p.Generation) || !validID(p.ID) || !validID(p.Lease) || (p.Error && len(p.Keyboard) > 0) {
		s.domainError(w, ErrInvalid)
		return
	}
	if err := aiValidateText(p.Text); err != nil {
		s.domainError(w, err)
		return
	}
	if err := p.Keyboard.validate(); err != nil {
		s.domainError(w, err)
		return
	}
	s.aiWrite(w, r, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		id, err := s.store.aiPublish(ctx, tx, timeline, generation, p)
		return map[string]string{"message_id": id}, 200, err
	})
}
func (s *server) aiMenu(w http.ResponseWriter, r *http.Request) {
	var client, revision, id string
	var expected int64
	var rows aiKeyboard
	if !aiRead(w, r, aiFields{"client_id": aiString(&client), "generation": aiString(&revision), "message_id": aiString(&id), "expected_edit_sequence": aiValue(&expected), "inline_keyboard": aiValue(&rows)}, nil) {
		return
	}
	if !validID(client) || !validID(revision) || !validID(id) || expected < 0 {
		s.domainError(w, ErrInvalid)
		return
	}
	if err := rows.validate(); err != nil {
		s.domainError(w, err)
		return
	}
	s.aiWrite(w, r, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		if revision != generation {
			return nil, 0, errAIStale
		}
		if err := aiCurrentClient(ctx, tx, generation, client); err != nil {
			return nil, 0, err
		}
		var owner string
		var native bool
		err := tx.QueryRowContext(ctx, `SELECT j.owner,`+aiNativeMenuGrant+aiOwnedMenuFrom+`WHERE `+aiOwnedMenuWhere+` AND j.client=? AND a.message=? AND a.version=?`, timeline, generation, client, id, expected).Scan(&owner, &native)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, 0, errAIStale
		}
		if err != nil {
			return nil, 0, err
		}
		if !s.store.aiOperators.allows(owner) {
			return nil, 0, errAIStale
		}
		version, err := aiEditMenu(ctx, tx, timeline, id)
		if err == nil {
			err = aiInstallMenu(ctx, tx, id, rows, native)
		}
		return map[string]any{"message_id": id, "edit_sequence": version}, 200, err
	})
}
