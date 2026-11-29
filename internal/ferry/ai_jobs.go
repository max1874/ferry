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
	errAISessionBusy = errors.New("connector busy")
)

func aiValidateText(text string) error {
	if integrationTokenInName.MatchString(text) {
		return fmt.Errorf("%w: text must not contain an integration credential", ErrInvalid)
	}
	return validateText(text)
}

// No queue daemon. Every consequential request observes timeouts under the
// writer lock. Never put a claimed job back on the ready list: after a lost
// claim response Ferry cannot establish whether the connector ran it.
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

type aiInvocation struct {
	ID, Revision, Kind, Text, Callback string
	// Omit absent media to preserve existing text-only admission digests.
	FileIDs []string `json:",omitempty"`
	// Omit absent replies for the same reason.
	ReplyTo    string `json:",omitempty"`
	ReplyGroup bool   `json:",omitempty"`
}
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
	if q.ReplyTo != "" && (q.Kind != "prompt" || q.FileIDs != nil || !validID(q.ReplyTo)) || q.ReplyGroup && q.ReplyTo == "" {
		return fmt.Errorf("%w: reply_to needs a text prompt without files", ErrInvalid)
	}
	if q.FileIDs != nil {
		if q.Kind != "prompt" || q.Callback != "" || len(q.FileIDs) == 0 || len(q.FileIDs) > aiMediaMaxFiles {
			return ErrInvalid
		}
		seen := make(map[string]bool, len(q.FileIDs))
		for _, id := range q.FileIDs {
			if !validID(id) || seen[id] {
				return ErrInvalid
			}
			seen[id] = true
		}
		if q.Text == "" {
			return nil
		}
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
func aiTextMessage(ctx context.Context, tx *sql.Tx, timeline, owner, name string, kind DeviceKind, text string, reply replyTarget) (string, error) {
	id, err := newID()
	if err != nil {
		return "", err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO messages(timeline_id,id,kind,sender_name,sender_kind,sender_device_id,text_body,created_at,reply_to_id,reply_to_group)
 VALUES(?,?,'text',?,?,NULLIF(?,''),?,?,NULLIF(?,''),?)`, timeline, id, name, kind, owner, text, time.Now().UTC().Format(time.RFC3339Nano), reply.ID, reply.Group)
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
	var version, media, turns, controls, boundaries, pending int
	err = tx.QueryRowContext(ctx, `SELECT coalesce(c.controls_version,0),coalesce(c.media_version,0),q.* FROM (SELECT
	 count(*) FILTER(WHERE state='queued' AND lane='turn'),count(*) FILTER(WHERE state='queued' AND lane<>'turn'),
	 count(*) FILTER(WHERE lane='boundary'),count(*) FROM ai_jobs WHERE generation=? AND state IN ('queued','claimed')) q
	 LEFT JOIN ai_clients c ON c.generation=? AND `+aiFresh, generation, generation).Scan(&version, &media, &turns, &controls, &boundaries, &pending)
	if err != nil {
		return receipt, false, err
	}
	if version == 0 {
		return receipt, false, errAIOffline
	}
	choice := aiChoice{label: q.Text, payload: q.Text, kind: q.Kind}
	if len(q.FileIDs) != 0 {
		if version != 2 || media != 1 {
			return receipt, false, errAIMediaUnavailable
		}
		if q.Text == "" {
			choice.label = fmt.Sprintf("Submitted %d attachments", len(q.FileIDs))
			if len(q.FileIDs) == 1 {
				choice.label = "Submitted 1 attachment"
			}
		}
	}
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
		if aiQueueCallback(c.text) {
			if err := s.aiQueueChoice(ctx, tx, timeline, generation, choice.message, c.text); err != nil {
				return receipt, false, err
			}
		}
		if version < 2 && !aiLegacyControl(choice.payload) {
			return receipt, false, fmt.Errorf("%w: unsupported by active connector", ErrInvalid)
		}
	}
	// Only an exact command that inspects Ferry's own waiting queue can be
	// admitted for an uncertain destination. Neither its label, a literal
	// prompt nor an opaque worker ticket proves that operation.
	if boundaries > 0 && !(choice.kind == "command" && choice.payload == "/queue") {
		return receipt, false, fmt.Errorf("%w: a session or menu change is pending; wait for it to finish or inspect /queue", errAISessionBusy)
	}
	if lane == "boundary" && pending > 0 {
		if turns > 0 {
			return receipt, false, fmt.Errorf("%w: waiting turns must settle before this change; inspect /queue or let them run", errAISessionBusy)
		}
		return receipt, false, fmt.Errorf("%w: wait for the current command or turn to finish, then retry the change", errAISessionBusy)
	}
	if (lane == "turn" && turns >= aiQueueLimit) || (lane != "turn" && controls >= 8) {
		return receipt, false, errAICapacity
	}
	if q.ReplyTo != "" {
		// The timeline shows the reply with a structured quote; the connector
		// receives the same labelled reference text the Web client used to send.
		// A group reply quotes its first file there, exactly like a reply to that file.
		if q.ReplyGroup {
			var admissible bool
			if err = tx.QueryRowContext(ctx, `SELECT `+replyOriginalAdmissible, q.ReplyTo, timeline, true).Scan(&admissible); err != nil {
				return receipt, false, err
			}
			if !admissible {
				return receipt, false, errReplyUnavailable
			}
		}
		if choice.payload, err = aiReplyPrompt(ctx, tx, timeline, q.ReplyTo, q.Text); err != nil {
			return receipt, false, err
		}
		if err = aiValidateText(choice.payload); err != nil {
			return receipt, false, err
		}
	}
	source, err := aiTextMessage(ctx, tx, timeline, device.ID, device.Name, device.Kind, choice.label, replyTarget{q.ReplyTo, q.ReplyGroup})
	if err != nil {
		return receipt, false, err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO ai_jobs(id,timeline,generation,owner,admission,kind,lane,state,source,origin,origin_version,payload,file_count) VALUES(?,?,?,?,?,?,?,'queued',?,?,?,?,?)`, q.ID, timeline, generation, device.ID, digest, choice.kind, lane, source, choice.message, choice.version, choice.payload, len(q.FileIDs))
	if err == nil && len(q.FileIDs) != 0 {
		err = s.aiBindFiles(ctx, tx, q, timeline, device.ID)
	}
	return receipt, true, err
}

type aiJob struct {
	ID          string             `json:"id"`
	Lease       string             `json:"lease"`
	Kind        string             `json:"kind"`
	Text        string             `json:"text"`
	Attachments []aiAttachmentInfo `json:"attachments,omitempty"`
}
type aiClaimValue struct {
	ViewTickets  bool             `json:"view_tickets,omitempty"`
	MediaVersion int              `json:"media_version,omitempty"`
	Generation   string           `json:"generation"`
	QueueCount   int              `json:"queue_count"`
	Job          *aiJob           `json:"job"`
	Cleared      *int64           `json:"cleared_count,omitempty"`
	Queue        *aiQueueSnapshot `json:"queue_snapshot,omitempty"`
	Ready        *int             `json:"queue_ready_count,omitempty"`
}

func (s *Store) aiNext(ctx context.Context, tx *sql.Tx, generation, client string, busy bool, version, media int, views bool) (aiClaimValue, error) {
	reply := aiClaimValue{Generation: generation, MediaVersion: media, ViewTickets: views}
	// First poll pins a client without disclosing any potentially stale work.
	// A concurrent second client, or a reused activation ID, cannot steal it.
	res, err := tx.ExecContext(ctx, `INSERT INTO ai_clients(client,generation,heartbeat,controls_version,media_version) VALUES(?,?,unixepoch(),?,?) ON CONFLICT DO NOTHING`, client, generation, version, media)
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
	res, err = tx.ExecContext(ctx, `UPDATE ai_clients SET heartbeat=unixepoch() WHERE client=? AND generation=? AND controls_version=? AND media_version=? AND `+aiFresh, client, generation, version, media)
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
	job, lane, err := s.aiQueueHead(ctx, tx, generation, busy)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return reply, err
	}
	if err == nil {
		if err = s.aiClaimFiles(ctx, tx, &job, media); err != nil {
			return reply, err
		}
		job.Lease, err = newID()
		if err != nil {
			return reply, err
		}
		if _, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state='claimed',payload=NULL,lease=?,client=? WHERE id=?`, job.Lease, client, job.ID); err != nil {
			return reply, err
		}
		reply.Job = &job
		if version == 2 && lane == "control" && job.Kind == "command" {
			if err = s.aiQueueClaim(ctx, tx, &reply); err != nil {
				return reply, err
			}
		}
		if lane == "boundary" {
			// A later-admitted /queue may have finished before the switch. Row
			// order alone can't fence replacement on its empty or spent reply.
			// Retire its menu version (edit sequences are nonnegative) without
			// editing its message: a spent Refresh still owns its queued job.
			if _, err = tx.ExecContext(ctx, `UPDATE ai_replies SET version=-1 WHERE expires=0 AND job IN
			 (SELECT id FROM ai_jobs WHERE generation=? AND rowid>(SELECT rowid FROM ai_jobs WHERE id=?))`, generation, job.ID); err != nil {
				return reply, err
			}
			// Publish ordinary edit deltas for all still-live keyboards.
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

func (p aiPublication) validate(artifacts bool) error {
	if !validID(p.Client) || !validID(p.Generation) || !validID(p.ID) || !validID(p.Lease) || (p.Error && (len(p.Keyboard) > 0 || artifacts)) {
		return ErrInvalid
	}
	if !artifacts || p.Text != "" {
		if err := aiValidateText(p.Text); err != nil {
			return err
		}
	}
	if artifacts {
		// Only model turns have artifact custody; their keyboards may offer
		// literal follow-ups, never native session/queue operations.
		for _, row := range p.Keyboard {
			for _, button := range row {
				if button.Command != "" {
					return ErrInvalid
				}
			}
		}
	}
	return p.Keyboard.validate()
}

type aiPublishGrant struct {
	state    string
	native   bool
	existing []byte
	reply    sql.NullString
}

func (s *Store) aiPublicationGrant(ctx context.Context, tx *sql.Tx, timeline, generation string, p aiPublication, artifacts bool) (aiPublishGrant, error) {
	var g aiPublishGrant
	if p.Generation != generation {
		return g, errAIStale
	}
	clientCheck := aiCurrentClient
	if artifacts {
		clientCheck = aiCurrentMediaClient
	}
	if err := clientCheck(ctx, tx, generation, p.Client); err != nil {
		return g, err
	}
	var owner string
	var artifactPrompt bool
	err := tx.QueryRowContext(ctx, `SELECT j.state,j.owner,(j.kind='prompt' AND j.lane='turn'),j.publication,m.id,`+aiNativeMenuGrant+` FROM ai_jobs j JOIN ai_valid_sources v ON v.id=j.id
 LEFT JOIN messages m ON m.id=j.reply AND m.timeline_id=j.timeline AND m.history_starred IS NOT NULL
 WHERE j.id=? AND j.timeline=? AND j.generation=? AND j.lease=? AND j.client=?`, p.ID, timeline, generation, p.Lease, p.Client).Scan(&g.state, &owner, &artifactPrompt, &g.existing, &g.reply, &g.native)
	if errors.Is(err, sql.ErrNoRows) {
		return g, errAIStale
	}
	if err != nil {
		return g, err
	}
	if !s.aiOperators.allows(owner) || (artifacts && !artifactPrompt) || (g.state != "claimed" && !g.reply.Valid) {
		return g, errAIStale
	}
	return g, s.aiCheckSourceFiles(ctx, tx, p.ID)
}

func (s *Store) aiPublish(ctx context.Context, tx *sql.Tx, timeline, generation string, p aiPublication, files ...aiStagedArtifact) (string, error) {
	g, err := s.aiPublicationGrant(ctx, tx, timeline, generation, p, len(files) != 0)
	if err != nil {
		return "", err
	}
	digest, err := aiPublicationDigest(p, files)
	if err != nil {
		return "", err
	}
	if g.state != "claimed" {
		if bytes.Equal(g.existing, digest) {
			if len(files) != 0 {
				if err := s.aiCheckPublishedFiles(ctx, tx, p.ID, len(files)); err != nil {
					return "", err
				}
			}
			return g.reply.String, nil
		}
		return "", errAIStale
	}
	// Keep the original publication digest for idempotent ACK recovery even
	// when a recalled waiting source requires withholding the projection.
	if err := s.aiQueuePublication(ctx, tx, timeline, generation, &p); err != nil {
		return "", err
	}
	var id string
	if p.Text != "" {
		id, err = aiTextMessage(ctx, tx, timeline, "", "Agent", DeviceKindBrowser, p.Text, replyTarget{})
		if err != nil {
			return "", err
		}
	}
	if len(files) != 0 {
		if err := s.aiInstallArtifacts(ctx, tx, timeline, p.ID, files); err != nil {
			return "", err
		}
		if id == "" {
			id = files[0].id
		}
	}
	if _, err = tx.ExecContext(ctx, `INSERT INTO ai_replies(message,job) VALUES(?,?)`, id, p.ID); err != nil {
		return "", err
	}
	if err = aiInstallMenu(ctx, tx, id, p.Keyboard, g.native); err != nil {
		return "", err
	}
	state := "completed"
	if p.Error {
		state = "failed"
	}
	_, err = tx.ExecContext(ctx, `UPDATE ai_jobs SET state=?,publication=?,reply=? WHERE id=?`, state, digest, id, p.ID)
	return id, err
}
