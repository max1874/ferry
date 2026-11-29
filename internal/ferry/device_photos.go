package ferry

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"strconv"
)

// One small, client-cropped photo per joined device. The foreign key removes
// it with the device, so a revoked device leaves no photo behind.
const devicePhotosSchema = `
CREATE TABLE IF NOT EXISTS device_photos (
    device_id TEXT PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
    revision TEXT NOT NULL CHECK(length(revision) = 16),
    media_type TEXT NOT NULL CHECK(media_type IN ('image/jpeg', 'image/png', 'image/webp')),
    data BLOB NOT NULL
);
`

const (
	maxDevicePhotoBytes     = 256 << 10
	maxDevicePhotoDimension = 1024
)

// Read at message-read time so a later photo change reaches earlier rows.
const senderPhotoColumn = `, (SELECT p.revision FROM device_photos p WHERE p.device_id = m.sender_device_id)`

type senderPhotoScanner struct{ m *Message }

func (s senderPhotoScanner) Scan(src any) error {
	switch v := src.(type) {
	case nil:
		return nil
	case string:
		s.m.SenderPhoto = v
	case []byte:
		s.m.SenderPhoto = string(v)
	default:
		return errors.New("stored sender photo revision is invalid")
	}
	return nil
}

// publishSender exposes the sending device. Agent results speak for
// themselves, not for the device that asked, so they carry neither field.
func publishSender(m *Message) {
	if m.Agent {
		m.SenderID, m.SenderPhoto, m.SenderDisplayName = "", "", ""
		return
	}
	m.SenderID = m.SenderDeviceID
	if m.SenderID == "" {
		m.SenderPhoto, m.SenderDisplayName = "", ""
	}
}

// devicePhotoType trusts only the bytes, never a declared type. JPEG and PNG
// must decode; WebP must be a well-formed RIFF/WEBP container.
func devicePhotoType(data []byte) (string, bool) {
	var mediaType string
	switch {
	case bytes.HasPrefix(data, []byte{0xFF, 0xD8, 0xFF}):
		mediaType = "image/jpeg"
	case bytes.HasPrefix(data, []byte("\x89PNG\r\n\x1a\n")):
		mediaType = "image/png"
	case len(data) >= 16 && string(data[:4]) == "RIFF" && string(data[8:12]) == "WEBP":
		size := binary.LittleEndian.Uint32(data[4:8])
		chunk := string(data[12:16])
		if uint64(size)+8 != uint64(len(data)) || (chunk != "VP8 " && chunk != "VP8L" && chunk != "VP8X") {
			return "", false
		}
		return "image/webp", true
	default:
		return "", false
	}
	config, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil || "image/"+format != mediaType || config.Width < 1 || config.Height < 1 ||
		config.Width > maxDevicePhotoDimension || config.Height > maxDevicePhotoDimension {
		return "", false
	}
	// The bounded header makes a full decode cheap; it rejects truncated data.
	if _, _, err := image.Decode(bytes.NewReader(data)); err != nil {
		return "", false
	}
	return mediaType, true
}

func (s *Store) setDevicePhoto(ctx context.Context, deviceID, mediaType string, data []byte) (string, error) {
	sum := sha256.Sum256(data)
	revision := hex.EncodeToString(sum[:8])
	result, err := s.db.ExecContext(ctx, `INSERT INTO device_photos(device_id, revision, media_type, data)
		SELECT id, ?, ?, ? FROM devices WHERE id = ?
		ON CONFLICT(device_id) DO UPDATE SET revision = excluded.revision, media_type = excluded.media_type, data = excluded.data`,
		revision, mediaType, data, deviceID)
	if err != nil {
		return "", fmt.Errorf("store device photo: %w", err)
	}
	if count, err := result.RowsAffected(); err != nil {
		return "", fmt.Errorf("read device photo result: %w", err)
	} else if count != 1 {
		return "", ErrUnauthorized
	}
	return revision, nil
}

func (s *Store) deleteDevicePhoto(ctx context.Context, deviceID string) error {
	if _, err := s.db.ExecContext(ctx, `DELETE FROM device_photos WHERE device_id = ?`, deviceID); err != nil {
		return fmt.Errorf("delete device photo: %w", err)
	}
	return nil
}

func (s *Store) devicePhoto(ctx context.Context, deviceID string) (revision, mediaType string, data []byte, err error) {
	err = s.db.QueryRowContext(ctx, `SELECT revision, media_type, data FROM device_photos WHERE device_id = ?`, deviceID).
		Scan(&revision, &mediaType, &data)
	if errors.Is(err, sql.ErrNoRows) {
		return "", "", nil, ErrNotFound
	}
	if err != nil {
		return "", "", nil, fmt.Errorf("read device photo: %w", err)
	}
	return revision, mediaType, data, nil
}

func (s *Store) devicePhotoRevision(ctx context.Context, deviceID string) (string, error) {
	var revision string
	err := s.db.QueryRowContext(ctx, `SELECT revision FROM device_photos WHERE device_id = ?`, deviceID).Scan(&revision)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", fmt.Errorf("read device photo revision: %w", err)
	}
	return revision, nil
}

// ownPhotoTarget admits a write only for the caller's own device id.
func ownPhotoTarget(w http.ResponseWriter, r *http.Request) (string, bool) {
	id := r.PathValue("device_id")
	if id != currentDevice(r).ID {
		writeError(w, http.StatusForbidden, "forbidden", "a device can change only its own photo")
		return "", false
	}
	return id, true
}

func (s *server) putDevicePhoto(w http.ResponseWriter, r *http.Request) {
	id, ok := ownPhotoTarget(w, r)
	if !ok {
		return
	}
	data, err := io.ReadAll(http.MaxBytesReader(w, r.Body, maxDevicePhotoBytes))
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, http.StatusRequestEntityTooLarge, "payload_too_large", "the photo must be at most 256 KiB")
		return
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, "invalid_request", "the photo could not be read")
		return
	}
	declared := r.Header.Get("Content-Type")
	mediaType, valid := devicePhotoType(data)
	if !valid || !hasMediaType(declared, mediaType) {
		writeError(w, http.StatusUnsupportedMediaType, "unsupported_media_type", "the photo must be a JPEG, PNG or WebP image of at most 1024×1024 whose bytes match its Content-Type")
		return
	}
	revision, err := s.store.setDevicePhoto(r.Context(), id, mediaType, data)
	if errors.Is(err, ErrUnauthorized) {
		s.unauthorized(w)
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"photo": revision})
}

func (s *server) deleteDevicePhoto(w http.ResponseWriter, r *http.Request) {
	id, ok := ownPhotoTarget(w, r)
	if !ok {
		return
	}
	if err := s.store.deleteDevicePhoto(r.Context(), id); err != nil {
		s.internalError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *server) getDevicePhoto(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("device_id")
	if !validID(id) {
		writeError(w, http.StatusNotFound, "not_found", "photo was not found")
		return
	}
	revision, mediaType, data, err := s.store.devicePhoto(r.Context(), id)
	if errors.Is(err, ErrNotFound) {
		writeError(w, http.StatusNotFound, "not_found", "photo was not found")
		return
	}
	if err != nil {
		s.internalError(w, err)
		return
	}
	// The stored type is one of three raster types checked on upload.
	w.Header().Set("Content-Type", mediaType)
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; sandbox")
	w.Header().Set("Content-Disposition", "inline")
	w.Header().Set("ETag", strconv.Quote(revision))
	w.Header().Set("Content-Length", strconv.Itoa(len(data)))
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(data)
}

// withSenderProfile completes a message built in memory rather than read back
// with the sender's current photo revision and display name.
func (s *server) withSenderProfile(ctx context.Context, m *Message) error {
	publishSender(m)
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
