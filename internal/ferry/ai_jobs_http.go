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
	if err == nil {
		err = aiDecodeFields(raw, required, optional)
	}
	if err != nil {
		writeError(w, 400, "invalid_request", "invalid local AI request fields")
		return false
	}
	return true
}

func aiDecodeFields(raw []byte, required, optional aiFields) error {
	if len(optional) > 0 {
		var keys map[string]json.RawMessage
		if err := json.Unmarshal(raw, &keys); err != nil {
			return err
		}
		for k, decode := range optional {
			if _, ok := keys[k]; ok {
				required[k] = decode
			}
		}
	}
	return decodeStrictObject(bytes.NewReader(raw), required)
}

func (s *server) aiJobError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, errAIStale):
		writeError(w, 409, "ai_stale", err.Error())
	case errors.Is(err, errAIMediaUnavailable):
		writeError(w, 409, "ai_media_unavailable", err.Error())
	case errors.Is(err, errAIOffline):
		writeError(w, 409, "ai_offline", err.Error())
	case errors.Is(err, errAISessionBusy):
		writeError(w, 409, "ai_session_busy", err.Error())
	case errors.Is(err, errReplyUnavailable):
		writeReplyUnavailable(w)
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
type aiWork func(context.Context, *sql.Tx, string, string) (any, int, error)

func (s *server) aiWrite(w http.ResponseWriter, r *http.Request, bridge bool, work aiWork) {
	body, status, err := s.aiTransaction(r.Context(), bridge, work)
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, status, body)
}

func (s *server) aiTransaction(ctx context.Context, bridge bool, work aiWork) (any, int, error) {
	tx, err := s.store.beginCatalogWrite(ctx)
	if err != nil {
		return nil, 0, err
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
		return nil, 0, err
	}
	// A refused request must not roll back timeout fencing. Conversely, a
	// late refusal (e.g. menu capacity after a source insert) must not commit
	// partial work. Only keep the sweep when rejecting a domain predicate.
	if _, err = tx.ExecContext(ctx, `SAVEPOINT ai_request`); err != nil {
		return nil, 0, err
	}
	body, status, err := work(ctx, tx, timeline, generation)
	if err == nil {
		err = tx.Commit()
	} else if errors.Is(err, errAIStale) || errors.Is(err, errAIOffline) || errors.Is(err, errAICapacity) || errors.Is(err, errAISessionBusy) || errors.Is(err, errAIMediaUnavailable) {
		if _, rollbackErr := tx.ExecContext(ctx, `ROLLBACK TO ai_request`); rollbackErr != nil {
			err = rollbackErr
		} else if commitErr := tx.Commit(); commitErr != nil {
			err = commitErr
		}
	}
	return body, status, err
}
func (s *server) aiInvoke(w http.ResponseWriter, r *http.Request) {
	var q aiInvocation
	// Distinguish a forbidden empty field from its absence.
	var text, callback *strictString
	if !aiRead(w, r, aiFields{"id": aiString(&q.ID), "kind": aiString(&q.Kind), "revision": aiString(&q.Revision)}, aiFields{"text": func(d *json.Decoder) error { text = new(strictString); return d.Decode(text) }, "callback_data": func(d *json.Decoder) error { callback = new(strictString); return d.Decode(callback) }, "file_ids": aiValue(&q.FileIDs), "reply_to": func(d *json.Decoder) error {
		if err := aiString(&q.ReplyTo)(d); err != nil || validID(q.ReplyTo) {
			return err
		}
		return ErrInvalid
	}, "reply_to_group": func(d *json.Decoder) error { return decodeReplyGroup(d, &q.ReplyGroup) }}) {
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
	version, media := 1, 0
	if !aiRead(w, r, aiFields{"client_id": aiString(&client), "busy": aiValue(&busy)}, aiFields{"controls_version": aiValue(&version), "media_version": func(d *json.Decoder) error {
		if err := aiValue(&media)(d); err != nil || media != 1 {
			return ErrInvalid
		}
		return nil
	}}) {
		return
	}
	// A header lets newer connectors poll older strict-JSON servers without
	// a speculative retry. Only the response confirms a media activation.
	if h := r.Header.Values("X-Ferry-AI-Media"); len(h) != 0 {
		if len(h) != 1 || h[0] != "1" {
			s.domainError(w, ErrInvalid)
			return
		}
		media = 1
	}
	// Views change only this V2 claim response. Older strict clients never
	// see the capability or extra queue snapshot field unless they offer it.
	views := r.Header.Values("X-Ferry-AI-Views")
	if len(views) != 0 && (len(views) != 1 || views[0] != "1" || version != 2) {
		s.domainError(w, ErrInvalid)
		return
	}
	if !validID(client) || (version != 1 && version != 2) || (media != 0 && version != 2) {
		s.domainError(w, ErrInvalid)
		return
	}
	s.aiWrite(w, r, true, func(ctx context.Context, tx *sql.Tx, _, generation string) (any, int, error) {
		reply, err := s.store.aiNext(ctx, tx, generation, client, busy, version, media, len(views) == 1)
		return reply, 200, err
	})
}
func (p *aiPublication) fields() aiFields {
	return aiFields{"client_id": aiString(&p.Client), "generation": aiString(&p.Generation), "id": aiString(&p.ID), "lease": aiString(&p.Lease), "text": aiString(&p.Text)}
}

func (s *server) aiResult(w http.ResponseWriter, r *http.Request) {
	if hasMediaType(r.Header.Get("Content-Type"), "multipart/form-data") {
		s.aiArtifactResult(w, r)
		return
	}
	var p aiPublication
	if !aiRead(w, r, p.fields(), aiFields{"inline_keyboard": aiValue(&p.Keyboard), "error": aiValue(&p.Error)}) {
		return
	}
	if err := p.validate(false); err != nil {
		s.domainError(w, err)
		return
	}
	body, status, err := s.aiPublishCommitted(r.Context(), p)
	if err != nil {
		s.aiJobError(w, err)
		return
	}
	writeJSON(w, status, body)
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
		var native bool
		err := tx.QueryRowContext(ctx, `SELECT `+aiNativeMenuGrant+aiOwnedMenuFrom+`WHERE `+aiOwnedMenuWhere+` AND j.client=? AND a.message=? AND a.version=?`, timeline, generation, client, id, expected).Scan(&native)
		if errors.Is(err, sql.ErrNoRows) {
			return nil, 0, errAIStale
		}
		if err != nil {
			return nil, 0, err
		}
		version, err := aiEditMenu(ctx, tx, timeline, id)
		if err == nil {
			err = aiInstallMenu(ctx, tx, id, rows, native)
		}
		return map[string]any{"message_id": id, "edit_sequence": version}, 200, err
	})
}

// A publication is acknowledged only after the fenced transaction commits.
func (s *server) aiPublishCommitted(ctx context.Context, p aiPublication, files ...aiStagedArtifact) (any, int, error) {
	return s.aiTransaction(ctx, true, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		id, err := s.store.aiPublish(ctx, tx, timeline, generation, p, files...)
		return map[string]string{"message_id": id}, 200, err
	})
}
