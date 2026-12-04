package ferry

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode"
)

const (
	aiMaxButtons  = 16
	aiMaxMenus    = 64
	aiMenuSeconds = 24 * 60 * 60
)

// Only this projection of a menu crosses the chat boundary. The scanner
// distinguishes a non-agent (SQL NULL) from an agent without live buttons.
const aiMessageColumn = `, COALESCE((SELECT CASE WHEN a.expires>unixepoch() AND a.version=COALESCE(e.sequence,0)
 AND m.history_starred IS NOT NULL AND EXISTS(SELECT 1 FROM ai_valid_sources v WHERE v.id=a.job)
 THEN a.markup ELSE '' END FROM ai_replies a WHERE a.message=m.id),
 (SELECT '' FROM ai_artifact_messages f WHERE f.message=m.id))`

type aiMarkup struct {
	Keyboard [][]aiButton `json:"inline_keyboard"`
}
type aiButton struct {
	Text     string `json:"text"`
	Callback string `json:"callback_data"`
}
type aiMarkupScanner struct{ m *Message }

func (s aiMarkupScanner) Scan(src any) error {
	if src == nil {
		return nil
	}
	raw, ok := src.(string)
	if !ok {
		return errors.New("invalid stored assistant metadata")
	}
	s.m.Agent = true
	if raw == "" {
		return nil
	}
	return json.Unmarshal([]byte(raw), &s.m.ReplyMarkup)
}

type aiOption struct {
	Text    string `json:"text"`
	Prompt  string `json:"prompt,omitempty"`
	Command string `json:"command,omitempty"`
}

func (o *aiOption) UnmarshalJSON(b []byte) error {
	var keys map[string]json.RawMessage
	if err := json.Unmarshal(b, &keys); err != nil {
		return err
	}
	fields := aiFields{"text": aiString(&o.Text)}
	if _, ok := keys["command"]; ok {
		fields["command"] = aiString(&o.Command)
	} else {
		fields["prompt"] = aiString(&o.Prompt)
	}
	return decodeStrictObject(bytes.NewReader(b), fields)
}

type aiKeyboard [][]aiOption

func (rows aiKeyboard) validate() error {
	count := 0
	if len(rows) > 8 {
		return fmt.Errorf("%w: too many keyboard rows", ErrInvalid)
	}
	for _, row := range rows {
		count += len(row)
		if len(row) == 0 || len(row) > 4 || count > aiMaxButtons {
			return fmt.Errorf("%w: invalid keyboard size", ErrInvalid)
		}
		for _, o := range row {
			if len(o.Text) > 128 || strings.ContainsFunc(o.Text, unicode.IsControl) || aiValidateText(o.Text) != nil || (o.Command == "") == (o.Prompt == "") {
				return fmt.Errorf("%w: invalid button", ErrInvalid)
			}
			if o.Command != "" {
				if _, err := parseAIControl(o.Command, true); err != nil {
					return err
				}
			} else if len(o.Prompt) > 4096 || aiValidateText(o.Prompt) != nil {
				return fmt.Errorf("%w: invalid button prompt", ErrInvalid)
			}
		}
	}
	return nil
}

// aiEditMenu produces an ordinary edit delta without touching text,
// sender or creation cursor. The edit trigger destroys all old callback IDs.
func aiEditMenu(ctx context.Context, tx *sql.Tx, timeline, message string) (int64, error) {
	var version int64
	err := tx.QueryRowContext(ctx, `INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id) VALUES(?,'Agent',?) RETURNING sequence`, message, timeline).Scan(&version)
	if err == nil {
		_, err = tx.ExecContext(ctx, `UPDATE ai_replies SET version=? WHERE message=?`, version, message)
	}
	return version, err
}

func aiInstallMenu(ctx context.Context, tx *sql.Tx, message string, rows aiKeyboard, native bool) error {
	if len(rows) == 0 {
		return nil
	}
	var count int
	if err := tx.QueryRowContext(ctx, `SELECT COUNT(*) FROM ai_replies WHERE expires>0`).Scan(&count); err != nil {
		return err
	}
	if count >= aiMaxMenus {
		return errAICapacity
	}
	markup := aiMarkup{Keyboard: make([][]aiButton, 0, len(rows))}
	for _, row := range rows {
		buttons := make([]aiButton, 0, len(row))
		for _, o := range row {
			id, err := newID()
			if err != nil {
				return err
			}
			kind, payload := "action", o.Prompt
			if o.Command != "" {
				if !native {
					return fmt.Errorf("%w: native controls require a control reply", ErrInvalid)
				}
				kind, payload = "command", o.Command
			}
			if _, err = tx.ExecContext(ctx, `INSERT INTO ai_choices(id,message,label,prompt,kind) VALUES(?,?,?,?,?)`, id, message, o.Text, payload, kind); err != nil {
				return err
			}
			buttons = append(buttons, aiButton{o.Text, id})
		}
		markup.Keyboard = append(markup.Keyboard, buttons)
	}
	raw, err := json.Marshal(markup)
	if err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `UPDATE ai_replies SET markup=?,expires=unixepoch()+? WHERE message=?`, string(raw), aiMenuSeconds, message)
	return err
}

// Both menu mutation and click require provenance, the current version and
// a live source. A joined device editing a connector reply cannot gain
// authorship of a new menu (or have its edit silently overwritten).
const aiNativeMenuGrant = `j.kind='command' AND j.lane<>'turn' AND EXISTS(SELECT 1 FROM ai_clients c WHERE c.client=j.client AND c.controls_version=2)`

const aiOwnedMenuFrom = ` FROM ai_replies a JOIN ai_jobs j ON j.id=a.job JOIN ai_valid_sources v ON v.id=j.id
 JOIN messages m ON m.id=a.message AND m.timeline_id=j.timeline LEFT JOIN message_edits e ON e.message_id=m.id `

// Don't let a replacement attach new buttons to an old context, even if the
// reply never had buttons to invalidate. Boundaries acquire client on claim.
const aiOwnedMenuWhere = ` j.timeline=? AND j.generation=? AND j.state='completed' AND m.history_starred IS NOT NULL AND a.version=COALESCE(e.sequence,0)
 AND NOT EXISTS(SELECT 1 FROM ai_jobs b WHERE b.client=j.client AND b.lane='boundary' AND b.rowid>j.rowid) `

type aiChoice struct {
	label, payload, kind, message string
	version                       int64
}

func aiConsume(ctx context.Context, tx *sql.Tx, timeline, generation, callback string) (aiChoice, error) {
	var a aiChoice
	err := tx.QueryRowContext(ctx, `SELECT c.label,c.prompt,c.kind,a.message`+aiOwnedMenuFrom+`JOIN ai_choices c ON c.message=a.message WHERE `+aiOwnedMenuWhere+` AND c.id=? AND a.expires>unixepoch()`, timeline, generation, callback).Scan(&a.label, &a.payload, &a.kind, &a.message)
	if errors.Is(err, sql.ErrNoRows) {
		return a, errAIStale
	}
	if err == nil {
		a.version, err = aiEditMenu(ctx, tx, timeline, a.message)
	}
	return a, err
}
