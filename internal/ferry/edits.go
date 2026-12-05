package ferry

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

const editsSchema = `
CREATE TABLE IF NOT EXISTS message_edits (
	sequence INTEGER PRIMARY KEY AUTOINCREMENT,
	message_id TEXT NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE,
	edited_by TEXT NOT NULL,
	editor_device_id TEXT CHECK(editor_device_id IS NULL OR length(editor_device_id) = 32)
);
`

type editRow struct {
	row        rowScanner
	sequence   *int64
	by, byName *string
}

func (r editRow) Scan(dest ...any) error {
	return r.row.Scan(append(dest, r.sequence, r.by, r.byName)...)
}

const modernMessageFrom = ` FROM messages m JOIN timelines t ON t.id=m.timeline_id LEFT JOIN message_edits e ON e.message_id = m.id `
const selectModernMessage = `SELECT ` + modernMessageColumns + modernMessageFrom

func (s *Store) EditText(ctx context.Context, requesterID, id, text string, expected int64) (Message, error) {
	return s.editTextWithPreviews(ctx, requesterID, id, text, expected, nil)
}

func (s *Store) editTextWithPreviews(ctx context.Context, requesterID, id, text string, expected int64, dismissed []string) (Message, error) {
	if !validID(requesterID) {
		return Message{}, ErrUnauthorized
	}
	if !validID(id) {
		return Message{}, ErrNotFound
	}
	if expected < 0 {
		return Message{}, fmt.Errorf("%w: expected_edit_sequence must be nonnegative", ErrInvalid)
	}
	if err := validateText(text); err != nil {
		return Message{}, err
	}
	if err := validateDismissedPreviews(dismissed); err != nil {
		return Message{}, err
	}
	tx, err := s.beginContentWrite(ctx)
	if err != nil {
		return Message{}, err
	}
	defer tx.Rollback()

	if err := snapshotTextBeforeEdit(ctx, tx, requesterID, id, expected); err != nil {
		return Message{}, fmt.Errorf("preserve previous text: %w", err)
	}
	// Claim the expected version under the same write lock as the snapshot.
	// REPLACE keeps only the latest metadata per message. AUTOINCREMENT keeps
	// its high-water mark even if recall deletes the last edited message.
	result, err := tx.ExecContext(ctx, `
		INSERT OR REPLACE INTO message_edits (message_id, edited_by, live_timeline_id, editor_device_id)
		SELECT m.id, d.name, m.timeline_id, d.id FROM messages m JOIN devices d ON d.id = ?
		LEFT JOIN message_edits e ON e.message_id = m.id
		WHERE m.timeline_id = ? AND m.id = ? AND m.kind = 'text' AND COALESCE(e.sequence, 0) = ?
		  AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)`, requesterID, timelineID(ctx), id, expected)
	if err != nil {
		return Message{}, fmt.Errorf("claim edit version: %w", err)
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return Message{}, err
	}
	if updated == 0 {
		return Message{}, editRejection(ctx, tx, requesterID, id)
	}
	if err := dismissMessagePreviews(ctx, tx, id, text, dismissed); err != nil {
		return Message{}, err
	}
	if _, err := tx.ExecContext(ctx, `UPDATE messages SET text_body = ? WHERE timeline_id = ? AND id = ?`, text, timelineID(ctx), id); err != nil {
		return Message{}, fmt.Errorf("replace message text: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO message_text_history
		(message_id,edit_sequence,text_body,edited_at,edited_by,editor_device_id)
		SELECT m.id,e.sequence,m.text_body,?,e.edited_by,e.editor_device_id
		FROM messages m JOIN message_edits e ON e.message_id=m.id WHERE m.timeline_id=? AND m.id=?`,
		time.Now().UTC().Format(time.RFC3339Nano), timelineID(ctx), id); err != nil {
		return Message{}, fmt.Errorf("preserve edited text: %w", err)
	}
	message, _, err := scanModernMessage(tx.QueryRowContext(ctx, selectModernMessage+`WHERE m.timeline_id = ? AND m.id = ?`, timelineID(ctx), id))
	if err != nil {
		return Message{}, err
	}
	if err := tx.Commit(); err != nil {
		return Message{}, err
	}
	return message, nil
}

// Diagnose a failed conditional write under the same lock, including a
// committed recall intent whose row has not yet been physically removed.
func editRejection(ctx context.Context, tx *sql.Tx, requesterID, id string) error {
	var live, available bool
	var kind sql.NullString
	err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM devices WHERE id = ?), EXISTS (SELECT 1 FROM timelines WHERE id = ?),
		(SELECT kind FROM messages m WHERE m.timeline_id = ? AND m.id = ? AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id))`,
		requesterID, timelineID(ctx), timelineID(ctx), id).Scan(&live, &available, &kind)
	switch {
	case err != nil:
		return err
	case !live:
		return ErrUnauthorized
	case !available:
		return ErrTimelineNotFound
	case !kind.Valid:
		return ErrNotFound
	case Kind(kind.String) != KindText:
		return fmt.Errorf("%w: only text messages can be edited", ErrInvalid)
	default:
		return ErrEditConflict
	}
}

func (s *Store) ListEdits(ctx context.Context, after int64, limit int) ([]Message, int64, error) {
	messages, err := s.queryModernMessages(ctx, `SELECT `+modernMessageColumns+` FROM message_edits e
		JOIN messages m ON m.id=e.message_id WHERE e.live_timeline_id=? AND e.sequence>?
		ORDER BY e.sequence LIMIT ?`, timelineID(ctx), after, limit)
	if len(messages) > 0 {
		after = messages[len(messages)-1].EditSequence
	}
	return messages, after, err
}

func (s *Store) queryModernMessages(ctx context.Context, query string, args ...any) ([]Message, error) {
	rows, err := s.db.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, fmt.Errorf("query messages: %w", err)
	}
	defer rows.Close()
	messages := make([]Message, 0)
	for rows.Next() {
		message, _, err := scanModernMessage(rows)
		if err != nil {
			return nil, err
		}
		messages = append(messages, message)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate messages: %w", err)
	}
	return messages, nil
}
