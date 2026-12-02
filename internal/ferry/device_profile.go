package ferry

// ListedDevice extends the connection identity only on GET /api/v1/devices.
type ListedDevice struct {
	Device
	LastSeenAt  string `json:"last_seen_at,omitempty"`
	Photo       string `json:"photo,omitempty"`
	DisplayName string `json:"display_name,omitempty"`
}

// Profile changes reach old rows when history is read again. The legacy
// projection deliberately uses messageColumns and scanMessage instead.
const modernMessageColumns = messageColumns + `,
	COALESCE((SELECT p.revision FROM device_photos p WHERE p.device_id = m.sender_device_id), ''),
	COALESCE((SELECT n.name FROM device_names n WHERE n.device_id = m.sender_device_id), '')`

type profileRow struct {
	row         rowScanner
	photo, name *string
}

func (r profileRow) Scan(dest ...any) error {
	return r.row.Scan(append(dest, r.photo, r.name)...)
}

func scanModernMessage(row rowScanner) (Message, string, error) {
	var photo, name string
	message, blob, err := scanMessage(profileRow{row, &photo, &name})
	if err != nil {
		return Message{}, "", err
	}
	message.SenderID = message.SenderDeviceID
	if message.SenderID != "" {
		message.SenderPhoto, message.SenderDisplayName = photo, name
	}
	return message, blob, nil
}
