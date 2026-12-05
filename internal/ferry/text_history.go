package ferry

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"net/url"
)

const textHistorySchema = `
CREATE TABLE IF NOT EXISTS message_text_history (
	message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
	edit_sequence INTEGER NOT NULL CHECK(edit_sequence >= 0),
	text_body TEXT NOT NULL,
	edited_at TEXT,
	edited_by TEXT NOT NULL,
	editor_device_id TEXT,
	PRIMARY KEY (message_id, edit_sequence)
);
`

type textRevision struct {
	EditSequence        int64  `json:"edit_sequence"`
	Text                string `json:"text"`
	EditedAt            string `json:"edited_at,omitempty"`
	EditedBy            string `json:"edited_by"`
	EditedByDisplayName string `json:"edited_by_display_name,omitempty"`
}

type textHistoryPage struct {
	MessageID           string         `json:"message_id"`
	CurrentEditSequence int64          `json:"current_edit_sequence"`
	Revisions           []textRevision `json:"revisions"`
	HasMore             bool           `json:"has_more"`
	NextBefore          int64          `json:"next_before"`
}

// The first write obtains SQLite's write lock and snapshots the version that
// the client actually reviewed. A later rejection rolls this back too. Old
// installations never stored past text or edit dates; preserve only the
// baseline we know, without inventing an original or an edit timestamp.
func snapshotTextBeforeEdit(ctx context.Context, tx *sql.Tx, requesterID, id string, expected int64) error {
	_, err := tx.ExecContext(ctx, `
		INSERT OR IGNORE INTO message_text_history
			(message_id, edit_sequence, text_body, edited_at, edited_by, editor_device_id)
		SELECT m.id, COALESCE(e.sequence,0), m.text_body,
			CASE WHEN e.sequence IS NULL THEN m.created_at END,
			COALESCE(e.edited_by,m.sender_name),
			CASE WHEN e.sequence IS NULL THEN m.sender_device_id ELSE e.editor_device_id END
		FROM messages m LEFT JOIN message_edits e ON e.message_id=m.id
		WHERE m.timeline_id=? AND m.id=? AND m.kind='text' AND COALESCE(e.sequence,0)=?
			AND EXISTS(SELECT 1 FROM devices WHERE id=?)
			AND NOT EXISTS(SELECT 1 FROM retractions WHERE message_id=m.id)`,
		timelineID(ctx), id, expected, requesterID)
	return err
}

func (s *Store) textHistory(ctx context.Context, id string, before int64, limit int) (textHistoryPage, error) {
	if !validID(id) {
		return textHistoryPage{}, ErrNotFound
	}
	if before < 0 || limit < 1 || limit > 100 {
		return textHistoryPage{}, ErrInvalid
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return textHistoryPage{}, err
	}
	defer tx.Rollback()
	current, _, err := scanModernMessage(tx.QueryRowContext(ctx, selectModernMessage+
		`WHERE m.timeline_id=? AND m.id=? AND m.kind='text'
		AND NOT EXISTS(SELECT 1 FROM retractions WHERE message_id=m.id)`, timelineID(ctx), id))
	if errors.Is(err, sql.ErrNoRows) {
		return textHistoryPage{}, ErrNotFound
	}
	if err != nil {
		return textHistoryPage{}, err
	}
	page := textHistoryPage{MessageID: id, CurrentEditSequence: current.EditSequence, Revisions: []textRevision{}}
	// The current text is also readable before its first edit, or after an
	// Agent menu-only edit. The UNION fills that version without persisting on
	// a GET. A single read transaction keeps the version and page consistent.
	rows, err := tx.QueryContext(ctx, `SELECT edit_sequence,text_body,edited_at,edited_by,display_name FROM (
		SELECT h.edit_sequence,h.text_body,COALESCE(h.edited_at,'') AS edited_at,h.edited_by,
			COALESCE((SELECT name FROM device_names WHERE device_id=h.editor_device_id),'') AS display_name
		FROM message_text_history h WHERE h.message_id=?
		UNION ALL
		SELECT COALESCE(e.sequence,0),m.text_body,CASE WHEN e.sequence IS NULL THEN m.created_at ELSE '' END,
			COALESCE(e.edited_by,m.sender_name),
			COALESCE((SELECT name FROM device_names WHERE device_id=
				CASE WHEN e.sequence IS NULL THEN m.sender_device_id ELSE e.editor_device_id END),'')
		FROM messages m LEFT JOIN message_edits e ON e.message_id=m.id
		WHERE m.id=? AND NOT EXISTS(SELECT 1 FROM message_text_history h
			WHERE h.message_id=m.id AND h.edit_sequence=COALESCE(e.sequence,0))
	) WHERE (?=0 OR edit_sequence<?) ORDER BY edit_sequence DESC LIMIT ?`, id, id, before, before, limit+1)
	if err != nil {
		return textHistoryPage{}, err
	}
	defer rows.Close()
	for rows.Next() {
		if len(page.Revisions) == limit {
			page.HasMore = true
			page.NextBefore = page.Revisions[len(page.Revisions)-1].EditSequence
			break
		}
		var revision textRevision
		if err := rows.Scan(&revision.EditSequence, &revision.Text, &revision.EditedAt, &revision.EditedBy, &revision.EditedByDisplayName); err != nil {
			return textHistoryPage{}, err
		}
		page.Revisions = append(page.Revisions, revision)
	}
	if err := rows.Err(); err != nil {
		return textHistoryPage{}, err
	}
	if err := rows.Close(); err != nil {
		return textHistoryPage{}, err
	}
	if err := tx.Commit(); err != nil {
		return textHistoryPage{}, err
	}
	return page, nil
}

func (s *server) textHistory(w http.ResponseWriter, r *http.Request) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "invalid text history query")
		return
	}
	before, limit, err := pageQuery(values)
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", err.Error())
		return
	}
	page, err := s.store.textHistory(r.Context(), r.PathValue("message_id"), before, limit)
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "text message was not found")
		return
	}
	if err != nil {
		s.domainError(w, err)
		return
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, page)
}
