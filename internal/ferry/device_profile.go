package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
)

// ListedDevice extends the connection identity only on GET /api/v1/devices.
type ListedDevice struct {
	Device
	LastSeenAt  string `json:"last_seen_at,omitempty"`
	Photo       string `json:"photo,omitempty"`
	DisplayName string `json:"display_name,omitempty"`
}

// Profile changes reach old rows when history is read again. The legacy
// projection deliberately uses messageColumns and scanMessage instead.
const modernMessageColumns = `m.sequence, m.id, m.kind, m.sender_name, m.sender_kind, m.sender_device_id, m.text_body, m.file_name, m.media_type, m.file_size, m.blob_name, m.created_at, m.file_presentation,
	COALESCE((SELECT p.revision FROM device_photos p WHERE p.device_id = m.sender_device_id), ''),
	COALESCE((SELECT n.name FROM device_names n WHERE n.device_id = m.sender_device_id), ''),
	COALESCE(e.sequence, 0), COALESCE(e.edited_by, ''),
	COALESCE((SELECT n.name FROM device_names n WHERE n.device_id = e.editor_device_id), ''), COALESCE(m.batch_id,'')` + messageLifecycleColumns + replyColumns + aiMessageColumn + dismissedPreviewColumn

type profileRow struct {
	row         rowScanner
	photo, name *string
}

func (r profileRow) Scan(dest ...any) error {
	return r.row.Scan(append(dest, r.photo, r.name)...)
}

func scanModernMessage(row rowScanner, extra ...any) (Message, string, error) {
	if len(extra) > 0 {
		row = appendedRow{row, extra}
	}
	var dismissed string
	row = appendedRow{row, []any{&dismissed}}
	var markup any
	row = appendedRow{row, []any{&markup}}
	var replyID, replyOriginal any
	row = appendedRow{row, []any{&replyID, &replyOriginal}}
	var photo, name, editedBy, editorName, batchID string
	var tags any
	row = appendedRow{row, []any{&tags}}
	var expiresAt sql.NullString
	row = appendedRow{row, []any{&expiresAt}}
	row = appendedRow{row, []any{&batchID}}
	var editSequence int64
	message, blob, err := scanMessage(profileRow{editRow{row, &editSequence, &editedBy, &editorName}, &photo, &name})
	if err != nil {
		return Message{}, "", err
	}
	if err := json.Unmarshal([]byte(dismissed), &message.DismissedPreviews); err != nil {
		return Message{}, "", fmt.Errorf("stored dismissed previews are invalid: %w", err)
	}
	if len(message.DismissedPreviews) == 0 {
		message.DismissedPreviews = nil
	}
	if editSequence < 0 || (editSequence == 0) != (editedBy == "") {
		return Message{}, "", fmt.Errorf("stored edit metadata is invalid")
	}
	// Like the sender's, the editor's shared name is resolved when the row is read; edits made before the
	// server recorded the editor keep only the connection name.
	message.EditSequence, message.EditedBy, message.EditedByDisplayName = editSequence, editedBy, editorName
	if batchID != "" && (!validID(batchID) || message.Kind != KindFile) {
		return Message{}, "", fmt.Errorf("invalid stored batch ID")
	}
	if expiresAt.Valid {
		if err := (expiresAtScanner{&message}).Scan(expiresAt.String); err != nil {
			return Message{}, "", err
		}
	}
	if err := (messageTagsScanner{&message}).Scan(tags); err != nil {
		return Message{}, "", err
	}
	if err := (replyIDScanner{&message}).Scan(replyID); err != nil {
		return Message{}, "", err
	}
	if err := (replyOriginalScanner{&message}).Scan(replyOriginal); err != nil {
		return Message{}, "", err
	}
	if err := (aiMarkupScanner{&message}).Scan(markup); err != nil {
		return Message{}, "", err
	}
	// File bytes remain immutable. Only an attributed connector file can
	// carry a menu edit, using the same cursor as connector text menus.
	if editSequence > 0 && message.Kind != KindText &&
		!(message.Kind == KindFile && message.Agent && editedBy == "Agent") {
		return Message{}, "", fmt.Errorf("stored edit metadata is invalid")
	}
	message.BatchID = batchID
	message.SenderID = message.SenderDeviceID
	if message.SenderID != "" {
		message.SenderPhoto, message.SenderDisplayName = photo, name
	}
	return message, blob, nil
}

// Appended columns follow the complete modern message projection.
type appendedRow struct {
	row   rowScanner
	extra []any
}

func (r appendedRow) Scan(dest ...any) error { return r.row.Scan(append(dest, r.extra...)...) }

// withSenderProfile completes a send response with the same current profile
// metadata as the modern feed, without waiting for the next history poll.
func (s *server) withSenderProfile(ctx context.Context, m *Message) error {
	m.SenderID = m.SenderDeviceID
	if m.SenderID == "" {
		return nil
	}
	revision, err := s.store.devicePhotoRevision(ctx, m.SenderID)
	if err != nil {
		return err
	}
	m.SenderPhoto = revision
	m.SenderDisplayName, err = s.store.deviceName(ctx, m.SenderID)
	return err
}
