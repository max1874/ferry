package ferry

import (
	"context"
	"fmt"
)

// legacyMaxFileBytes is the largest file the released Android app (FerryDrop
// 1.0.1 (3), shipped with Ferry 1.0.5) accepts in a message page. It is that
// reader's limit, not the Server's upload limit.
const legacyMaxFileBytes = 64 << 20

// GET /api/v1/messages is the feed released clients read, and their decoders
// reject a whole page because of one row they cannot read: Android over a file
// larger than legacyMaxFileBytes, Android and iOS over a kind other than text
// or file. The OpenAPI contract declares these objects closed, so their wire
// fields are spelled out here rather than serializing Message: a field added
// for newer clients cannot reach this feed by accident.
type legacyMessage struct {
	ID              string      `json:"id"`
	Sequence        int64       `json:"sequence"`
	Kind            Kind        `json:"kind"`
	SenderName      string      `json:"sender_name"`
	SenderKind      DeviceKind  `json:"sender_kind"`
	IsCurrentDevice bool        `json:"is_current_device"`
	CreatedAt       string      `json:"created_at"`
	Text            *string     `json:"text,omitempty"`
	File            *legacyFile `json:"file,omitempty"`
}

type legacyFile struct {
	Name        string `json:"name"`
	MediaType   string `json:"media_type"`
	Size        int64  `json:"size"`
	DownloadURL string `json:"download_url"`
}

// listLegacyMessages leaves out rows released clients cannot read before
// LIMIT applies. Clients stop paging at the first page shorter than limit, so
// filtering afterwards would let a run of such rows end their sync early. The
// cursor only advances to returned rows, and an empty page echoes after.
func (s *Store) listLegacyMessages(ctx context.Context, deviceID string, after int64, limit int) ([]legacyMessage, int64, error) {
	rows, err := s.db.QueryContext(ctx, `
        SELECT `+messageColumns+`
        FROM messages
        WHERE timeline_id = ? AND sequence > ? AND (kind = 'text' OR (kind = 'file' AND file_size <= ?))
        ORDER BY sequence ASC
        LIMIT ?
    `, defaultTimelineID, after, legacyMaxFileBytes, limit)
	if err != nil {
		return nil, after, fmt.Errorf("query messages: %w", err)
	}
	defer rows.Close()

	messages := make([]legacyMessage, 0)
	nextCursor := after
	for rows.Next() {
		message, _, err := scanMessage(rows)
		if err != nil {
			return nil, after, err
		}
		messages = append(messages, newLegacyMessage(message, deviceID))
		nextCursor = message.Sequence
	}
	if err := rows.Err(); err != nil {
		return nil, after, fmt.Errorf("iterate messages: %w", err)
	}
	return messages, nextCursor, nil
}

func newLegacyMessage(message Message, deviceID string) legacyMessage {
	item := legacyMessage{
		ID:              message.ID,
		Sequence:        message.Sequence,
		Kind:            message.Kind,
		SenderName:      message.SenderName,
		SenderKind:      message.SenderKind,
		IsCurrentDevice: message.SenderDeviceID != "" && message.SenderDeviceID == deviceID,
		CreatedAt:       message.CreatedAt,
		Text:            message.Text,
	}
	if file := message.File; file != nil {
		item.File = &legacyFile{Name: file.Name, MediaType: file.MediaType, Size: file.Size, DownloadURL: file.DownloadURL}
	}
	return item
}
