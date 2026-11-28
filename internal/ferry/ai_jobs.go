package ferry

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"time"
)

// Heartbeat age is measured on Ferry, never from a peer's clock.
const aiFresh = `heartbeat BETWEEN unixepoch()-15 AND unixepoch()`

var (
	errAIStale       = errors.New("interaction, source or connector activation is no longer current")
	errAIOffline     = errors.New("local AI connector is offline")
	errAICapacity    = errors.New("local AI capacity reached")
	errAISessionBusy = errors.New("session choice requires settled work; check the queue and retry")
)

func aiValidateText(text string) error {
	if integrationTokenInName.MatchString(text) {
		return fmt.Errorf("%w: text must not contain an integration credential", ErrInvalid)
	}
	return validateText(text)
}

// No queue daemon. Every consequential request observes timeouts under the
// writer lock. Never put a claimed job back on the ready list: after a lost
// claim response nobody can establish whether Pi has run it.
func aiSweep(ctx context.Context, tx *sql.Tx, generation string) error {
	// If a switch's source was recalled/edited after claim, nobody can tell
	// which session the worker now controls. Retire that activation just like
	// a lost heartbeat rather than sending a new turn to an unknown target.
	res, err := tx.ExecContext(ctx, `UPDATE ai_clients SET heartbeat=0 WHERE generation=? AND heartbeat>0 AND (NOT (`+aiFresh+`)
	 OR EXISTS(SELECT 1 FROM ai_jobs b WHERE b.client=ai_clients.client AND b.lane='boundary' AND b.state='unknown'))`, generation)
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n > 0 {
		if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state=CASE state WHEN 'claimed' THEN 'unknown' ELSE 'cancelled' END,payload=NULL WHERE generation=? AND state IN ('queued','claimed')`, generation); err != nil {
			return err
		}
	}
	// Publishing expiration on the edit feed makes open tabs drop dead buttons.
	// The edit trigger deletes the private prompts, not just the display copy.
	_, err = tx.ExecContext(ctx, `INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id)
 SELECT m.id,'Agent',m.timeline_id FROM ai_replies a JOIN messages m ON m.id=a.message JOIN ai_jobs j ON j.id=a.job
 WHERE a.expires>0 AND (a.expires<=unixepoch() OR NOT EXISTS(SELECT 1 FROM ai_clients c WHERE c.client=j.client AND c.heartbeat>0)
 OR NOT EXISTS(SELECT 1 FROM ai_valid_sources v WHERE v.id=j.id)) AND m.history_starred IS NOT NULL`)
	return err
}

func aiCurrentClient(ctx context.Context, tx *sql.Tx, generation, client string) error {
	var current bool
	err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM ai_clients WHERE generation=? AND client=? AND `+aiFresh+`)`, generation, client).Scan(&current)
	if err == nil && !current {
		return errAIStale
	}
	return err
}

type aiInvocation struct{ ID, Revision, Kind, Text, Callback string }
type aiReceiptValue struct {
	ID    string `json:"id"`
	State string `json:"state"`
}

func aiDigest(v any) ([]byte, error) {
	raw, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	digest := sha256.Sum256(raw)
	return digest[:], nil
}
func (q aiInvocation) validate() error {
	if !validID(q.ID) || !validID(q.Revision) {
		return ErrInvalid
	}
	switch q.Kind {
	case "action":
		if !validID(q.Callback) || q.Text != "" {
			return ErrInvalid
		}
		return nil
	case "command":
		if _, err := parseAIControl(q.Text, false); err != nil {
			return err
		}
	case "prompt":
	default:
		return ErrInvalid
	}
	if q.Callback != "" {
		return ErrInvalid
	}
	return aiValidateText(q.Text)
}
func aiTextMessage(ctx context.Context, tx *sql.Tx, timeline, owner, name string, kind DeviceKind, text string) (string, error) {
	id, err := newID()
	if err != nil {
		return "", err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO messages(timeline_id,id,kind,sender_name,sender_kind,sender_device_id,text_body,created_at)
 VALUES(?,?,'text',?,?,NULLIF(?,''),?,?)`, timeline, id, name, kind, owner, text, time.Now().UTC().Format(time.RFC3339Nano))
	return id, err
}
func (s *Store) aiAdmit(ctx context.Context, tx *sql.Tx, device Device, timeline, generation string, q aiInvocation) (aiReceiptValue, bool, error) {
	receipt := aiReceiptValue{q.ID, "queued"}
	if generation != q.Revision {
		return receipt, false, errAIStale
	}
	digest, err := aiDigest(q)
	if err != nil {
		return receipt, false, err
	}
	var admission []byte
	var owner, scope string
	err = tx.QueryRowContext(ctx, `SELECT admission,owner,timeline,state FROM ai_jobs WHERE id=?`, q.ID).Scan(&admission, &owner, &scope, &receipt.State)
	if err == nil {
		if owner != device.ID || scope != timeline || !bytes.Equal(digest, admission) {
			return receipt, false, errAIStale
		}
		return receipt, false, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return receipt, false, err
	}
	var version, turns, controls, boundaries, pending int
	err = tx.QueryRowContext(ctx, `SELECT coalesce((SELECT controls_version FROM ai_clients WHERE generation=? AND `+aiFresh+`),0),
	 count(*) FILTER(WHERE state='queued' AND lane='turn'),count(*) FILTER(WHERE state='queued' AND lane<>'turn'),
	 count(*) FILTER(WHERE lane='boundary'),count(*) FROM ai_jobs WHERE generation=? AND state IN ('queued','claimed')`, generation, generation).Scan(&version, &turns, &controls, &boundaries, &pending)
	if err != nil {
		return receipt, false, err
	}
	if version == 0 {
		return receipt, false, errAIOffline
	}
	choice := aiChoice{label: q.Text, payload: q.Text, kind: q.Kind}
	if q.Kind == "action" {
		choice, err = aiConsume(ctx, tx, timeline, generation, q.Callback)
		if err != nil {
			return receipt, false, err
		}
	}
	// Determine authority from the registered choice, never from its label or
	// the spelling of a prompt. The admission hash above stays the original
	// operator request, so a replay needs neither a live handle nor reexecution.
	lane := "turn"
	if choice.kind == "command" {
		c, err := parseAIControl(choice.payload, q.Kind == "action")
		if err != nil {
			return receipt, false, err
		}
		choice.payload, lane = c.text, c.lane
		if version < 2 && !aiLegacyControl(choice.payload) {
			return receipt, false, fmt.Errorf("%w: unsupported by active connector", ErrInvalid)
		}
	}
	// A switch must not overtake a previously admitted turn. Conversely, do
	// not admit *any* work for an uncertain destination until it settles.
	if boundaries > 0 || (lane == "boundary" && pending > 0) {
		return receipt, false, errAISessionBusy
	}
	if (lane == "turn" && turns >= 16) || (lane != "turn" && controls >= 8) {
		return receipt, false, errAICapacity
	}
	source, err := aiTextMessage(ctx, tx, timeline, device.ID, device.Name, device.Kind, choice.label)
	if err != nil {
		return receipt, false, err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO ai_jobs(id,timeline,generation,owner,admission,kind,lane,state,source,origin,origin_version,payload) VALUES(?,?,?,?,?,?,?,'queued',?,?,?,?)`, q.ID, timeline, generation, device.ID, digest, choice.kind, lane, source, choice.message, choice.version, choice.payload)
	return receipt, true, err
}

type aiJob struct {
	ID    string `json:"id"`
	Lease string `json:"lease"`
	Kind  string `json:"kind"`
	Text  string `json:"text"`
}
type aiClaimValue struct {
	Generation string `json:"generation"`
	QueueCount int    `json:"queue_count"`
	Job        *aiJob `json:"job"`
	Cleared    *int64 `json:"cleared_count,omitempty"`
}

func (s *Store) aiNext(ctx context.Context, tx *sql.Tx, generation, client string, busy bool, version int) (aiClaimValue, error) {
	reply := aiClaimValue{Generation: generation}
	// First poll pins a client without disclosing any potentially stale work.
	// A concurrent second client, or a reused activation ID, cannot steal it.
	res, err := tx.ExecContext(ctx, `INSERT INTO ai_clients(client,generation,heartbeat,controls_version) VALUES(?,?,unixepoch(),?) ON CONFLICT DO NOTHING`, client, generation, version)
	if err != nil {
		return reply, err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return reply, err
	}
	if n == 1 {
		return reply, nil
	}
	// Pin the negotiated protocol for the whole activation, including polls
	// made after a lost response. A downgrade cannot claim an expanded job.
	res, err = tx.ExecContext(ctx, `UPDATE ai_clients SET heartbeat=unixepoch() WHERE client=? AND generation=? AND controls_version=? AND `+aiFresh, client, generation, version)
	if err != nil {
		return reply, err
	}
	n, err = res.RowsAffected()
	if err != nil {
		return reply, err
	}
	if n != 1 {
		return reply, errAIStale
	}
	job := aiJob{}
	var owner, lane string
	err = tx.QueryRowContext(ctx, `SELECT j.id,j.kind,j.payload,j.owner,j.lane FROM ai_jobs j JOIN ai_valid_sources v ON j.id=v.id
 WHERE j.generation=? AND j.state='queued' AND NOT EXISTS(SELECT 1 FROM ai_jobs WHERE generation=? AND state='claimed' AND lane<>'turn')
 AND (j.lane='control' OR (?=0 AND NOT EXISTS(SELECT 1 FROM ai_jobs WHERE generation=? AND state='claimed')))
 ORDER BY (j.lane='control') DESC,j.rowid LIMIT 1`, generation, generation, busy, generation).Scan(&job.ID, &job.Kind, &job.Text, &owner, &lane)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return reply, err
	}
	if err == nil {
		if !s.aiOperators.allows(owner) {
			return reply, errAIStale
		}
		job.Lease, err = newID()
		if err != nil {
			return reply, err
		}
		if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state='claimed',payload=NULL,lease=?,client=? WHERE id=?`, job.Lease, client, job.ID); err != nil {
			return reply, err
		}
		reply.Job = &job
		if lane == "boundary" {
			// Previously offered follow-ups (literal and native) belong to the
			// old context. Fail closed even if the switch's outcome is unknown.
			_, err = tx.ExecContext(ctx, `INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id)
			 SELECT m.id,'Agent',m.timeline_id FROM ai_replies a JOIN messages m ON m.id=a.message JOIN ai_jobs j ON j.id=a.job
			 WHERE j.generation=? AND a.expires>0 AND m.history_starred IS NOT NULL`, generation)
			if err != nil {
				return reply, err
			}
		}
		if job.Kind == "command" && (job.Text == "/stop" || job.Text == "/queue clear") {
			res, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state='cancelled',payload=NULL WHERE generation=? AND state='queued' AND lane='turn'`, generation)
			if err != nil {
				return reply, err
			}
			n, err = res.RowsAffected()
			if err != nil {
				return reply, err
			}
			reply.Cleared = &n
		}
	}
	err = tx.QueryRowContext(ctx, `SELECT count(*) FROM ai_jobs WHERE generation=? AND state='queued' AND lane='turn'`, generation).Scan(&reply.QueueCount)
	return reply, err
}

type aiPublication struct {
	Client, Generation, ID, Lease, Text string
	Keyboard                            aiKeyboard
	Error                               bool
}

func (s *Store) aiPublish(ctx context.Context, tx *sql.Tx, timeline, generation string, p aiPublication) (string, error) {
	if p.Generation != generation {
		return "", errAIStale
	}
	if err := aiCurrentClient(ctx, tx, generation, p.Client); err != nil {
		return "", err
	}
	var state, owner string
	var native bool
	var existing []byte
	var reply sql.NullString
	err := tx.QueryRowContext(ctx, `SELECT j.state,j.owner,j.publication,m.id,`+aiNativeMenuGrant+` FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id
 LEFT JOIN messages m ON m.id=j.reply AND m.timeline_id=j.timeline AND m.history_starred IS NOT NULL
 WHERE j.id=? AND j.timeline=? AND j.generation=? AND j.lease=? AND j.client=?`, p.ID, timeline, generation, p.Lease, p.Client).Scan(&state, &owner, &existing, &reply, &native)
	if errors.Is(err, sql.ErrNoRows) {
		return "", errAIStale
	}
	if err != nil {
		return "", err
	}
	if !s.aiOperators.allows(owner) {
		return "", errAIStale
	}
	digest, err := aiDigest(p)
	if err != nil {
		return "", err
	}
	if state != "claimed" {
		if reply.Valid && bytes.Equal(existing, digest) {
			return reply.String, nil
		}
		return "", errAIStale
	}
	id, err := aiTextMessage(ctx, tx, timeline, "", "Agent", DeviceKindBrowser, p.Text)
	if err != nil {
		return "", err
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO ai_replies(message,job) VALUES(?,?)`, id, p.ID); err != nil {
		return "", err
	}
	if err = aiInstallMenu(ctx, tx, id, p.Keyboard, native); err != nil {
		return "", err
	}
	state = "completed"
	if p.Error {
		state = "failed"
	}
	_, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state=?,publication=?,reply=? WHERE id=?`, state, digest, id, p.ID)
	return id, err
}
