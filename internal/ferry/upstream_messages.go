package ferry

import "context"

const upstreamMaxFileBytes = 64 << 20

// v1.0.5's text, file and nested file-info objects are closed. Keep their
// wire fields explicit rather than serializing the evolving fork models.
type upstreamMessage struct {
	ID              string        `json:"id"`
	Sequence        int64         `json:"sequence"`
	Kind            Kind          `json:"kind"`
	SenderName      string        `json:"sender_name"`
	SenderKind      DeviceKind    `json:"sender_kind"`
	IsCurrentDevice bool          `json:"is_current_device"`
	CreatedAt       string        `json:"created_at"`
	Text            *string       `json:"text,omitempty"`
	File            *upstreamFile `json:"file,omitempty"`
}

type upstreamFile struct {
	Name        string `json:"name"`
	MediaType   string `json:"media_type"`
	Size        int64  `json:"size"`
	DownloadURL string `json:"download_url"`
}

func (s *Store) listUpstreamMessages(ctx context.Context, deviceID string, after int64, limit int) ([]upstreamMessage, int64, error) {
	// Filter before LIMIT so a run of oversized files cannot truncate a page.
	// As upstream, a pending recall is still listed until cleanup completes.
	rows, err := s.db.QueryContext(ctx, `SELECT `+baseMessageColumns+` FROM messages m JOIN timelines t ON t.id = m.timeline_id
		WHERE m.timeline_id = ? AND m.sequence > ? AND (m.kind != 'file' OR m.file_size <= ?)
		ORDER BY m.sequence LIMIT ?`, defaultTimelineID, after, upstreamMaxFileBytes, limit)
	if err != nil {
		return nil, after, err
	}
	defer rows.Close()

	messages := make([]upstreamMessage, 0)
	next := after
	for rows.Next() {
		m, _, err := scanMessageRow(rows, false)
		if err != nil {
			return nil, after, err
		}
		item := upstreamMessage{
			ID: m.ID, Sequence: m.Sequence, Kind: m.Kind, CreatedAt: m.CreatedAt,
			SenderName: m.SenderName, SenderKind: m.SenderKind, IsCurrentDevice: m.SenderDeviceID == deviceID,
			Text: m.Text,
		}
		if f := m.File; f != nil {
			item.File = &upstreamFile{Name: f.Name, MediaType: f.MediaType, Size: f.Size, DownloadURL: f.DownloadURL}
		}
		messages = append(messages, item)
		next = m.Sequence
	}
	if err := rows.Err(); err != nil {
		return nil, after, err
	}
	return messages, next, nil
}
