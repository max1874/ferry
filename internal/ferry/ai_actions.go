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
const aiMessageColumn = `, (SELECT CASE WHEN a.expires>unixepoch() AND a.version=COALESCE(e.sequence,0)
 AND m.history_starred IS NOT NULL AND EXISTS(SELECT 1 FROM ai_valid_sources v WHERE v.id=a.job)
 THEN a.markup ELSE '' END FROM ai_replies a WHERE a.message=m.id)`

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
	Text   string `json:"text"`
	Prompt string `json:"prompt"`
}

func (o *aiOption) UnmarshalJSON(b []byte) error {
	return decodeStrictObject(bytes.NewReader(b), map[string]func(*json.Decoder) error{"text": aiString(&o.Text), "prompt": aiString(&o.Prompt)})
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
			if len(o.Text) > 128 || strings.ContainsFunc(o.Text, unicode.IsControl) || len(o.Prompt) > 4096 || aiValidateText(o.Text) != nil || aiValidateText(o.Prompt) != nil {
				return fmt.Errorf("%w: invalid button label or prompt", ErrInvalid)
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

func aiInstallMenu(ctx context.Context, tx *sql.Tx, message string, rows aiKeyboard) error {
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
			if _, err = tx.ExecContext(ctx, `INSERT INTO ai_choices(id,message,label,prompt) VALUES(?,?,?,?)`, id, message, o.Text, o.Prompt); err != nil {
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
// a live source. A joined device editing an assistant message cannot gain
// authorship of a new menu (or have its edit silently overwritten).
const aiOwnedMenuFrom = ` FROM ai_replies a JOIN ai_jobs j ON j.id=a.job JOIN ai_valid_sources v ON v.id=j.id
 JOIN messages m ON m.id=a.message AND m.timeline_id=j.timeline LEFT JOIN message_edits e ON e.message_id=m.id `
const aiOwnedMenuWhere = ` j.timeline=? AND j.generation=? AND j.state='completed' AND m.history_starred IS NOT NULL AND a.version=COALESCE(e.sequence,0) `

type aiChoice struct {
	label, prompt, message string
	version                int64
}

func aiConsume(ctx context.Context, tx *sql.Tx, timeline, generation, callback string) (aiChoice, error) {
	var a aiChoice
	err := tx.QueryRowContext(ctx, `SELECT c.label,c.prompt,a.message`+aiOwnedMenuFrom+`JOIN ai_choices c ON c.message=a.message WHERE `+aiOwnedMenuWhere+` AND c.id=? AND a.expires>unixepoch()`, timeline, generation, callback).Scan(&a.label, &a.prompt, &a.message)
	if errors.Is(err, sql.ErrNoRows) {
		return a, errAIStale
	}
	if err == nil {
		a.version, err = aiEditMenu(ctx, tx, timeline, a.message)
	}
	return a, err
}
