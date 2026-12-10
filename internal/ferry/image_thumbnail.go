package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	_ "image/gif"
	"image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"github.com/gen2brain/gav1d/avif"
	"github.com/gen2brain/h265/heic"
	_ "golang.org/x/image/bmp"
	"golang.org/x/image/draw"
	_ "golang.org/x/image/tiff"
	_ "golang.org/x/image/webp"
)

const (
	thumbnailEdge                = 512
	thumbnailBytes               = 384 << 10
	previewLifetime              = 60 * 24 * time.Hour
	previewDiskBytes       int64 = 512 << 20
	previewDiskEntries           = 4096
	previewValidationBatch       = 256
)

const imagePreviewSchema = `
CREATE TABLE IF NOT EXISTS image_preview_cache (
	message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
	variant TEXT NOT NULL CHECK(variant IN ('thumbnail', 'preview')),
	created_at INTEGER NOT NULL,
	size INTEGER NOT NULL CHECK(size > 0),
	PRIMARY KEY(message_id, variant)
);
CREATE INDEX IF NOT EXISTS image_preview_age ON image_preview_cache(created_at);
`

func imagePreviewEligible(file *FileInfo) bool {
	if file == nil || !strings.HasPrefix(strings.ToLower(file.MediaType), "image/") || file.Size <= 0 {
		return false
	}
	limit := int64(8 << 20)
	switch file.Presentation {
	case ImagePresentationImage:
		limit = MaxImageBytes
	case "":
	default:
		return false
	}
	return file.Size <= limit
}

func previewSuffix(variant string) string {
	if variant == "thumbnail" {
		return ".thumbnail.jpg"
	}
	return ".preview.jpg"
}

// Reads and maintenance share the existing single decode slot. A cache hit
// never decodes the original, and a view cannot make several 64M-pixel decodes
// contend for memory. Durable metadata bounds disk use without rescanning all
// originals on each request.
func (s *Store) OpenThumbnail(ctx context.Context, id string, now time.Time) (*os.File, time.Time, error) {
	message, original, err := s.OpenFile(ctx, id)
	if err != nil {
		return nil, time.Time{}, err
	}
	defer original.Close()
	if !imagePreviewEligible(message.File) {
		return nil, time.Time{}, ErrNotFound
	}
	select {
	case s.rendering <- struct{}{}:
		defer func() { <-s.rendering }()
	case <-ctx.Done():
		return nil, time.Time{}, ctx.Err()
	}
	if file, created, err := s.cachedImagePreview(ctx, id, "thumbnail", now); err != nil || file != nil {
		return file, created.Add(previewLifetime), err
	}
	img, err := decodeThumbnailSource(original, message.File.MediaType)
	if err != nil {
		return nil, time.Time{}, fmt.Errorf("%w: image thumbnail unavailable", ErrNotFound)
	}
	if err := ctx.Err(); err != nil {
		return nil, time.Time{}, err
	}
	b := img.Bounds()
	if b.Dx() < 1 || b.Dy() < 1 || int64(b.Dx())*int64(b.Dy()) > maxRenderedPixels {
		return nil, time.Time{}, ErrNotFound
	}
	width, height := b.Dx(), b.Dy()
	if width > thumbnailEdge || height > thumbnailEdge {
		if width >= height {
			height = max(1, height*thumbnailEdge/width)
			width = thumbnailEdge
		} else {
			width = max(1, width*thumbnailEdge/height)
			height = thumbnailEdge
		}
	}
	small := image.NewRGBA(image.Rect(0, 0, width, height))
	draw.Draw(small, small.Bounds(), &image.Uniform{color.White}, image.Point{}, draw.Src)
	draw.ApproxBiLinear.Scale(small, small.Bounds(), img, b, draw.Over, nil)
	if strings.EqualFold(message.File.MediaType, "image/jpeg") {
		small = orientThumbnail(small, jpegOrientation(original))
	}
	var encoded thumbnailBuffer
	if err := jpeg.Encode(&encoded, small, &jpeg.Options{Quality: 72}); err != nil {
		return nil, time.Time{}, err
	}
	if err := s.publishImagePreview(ctx, id, "thumbnail", encoded.data, now); err != nil {
		return nil, time.Time{}, err
	}
	if err := s.pruneImagePreviewsLocked(ctx, now, previewDiskBytes, previewDiskEntries); err != nil {
		return nil, time.Time{}, err
	}
	file, err := os.Open(filepath.Join(s.blobsDir, id+previewSuffix("thumbnail")))
	return file, now.Add(previewLifetime), err
}

type thumbnailBuffer struct{ data []byte }

func (b *thumbnailBuffer) Write(p []byte) (int, error) {
	if len(p) > thumbnailBytes-len(b.data) {
		return 0, ErrTooLarge
	}
	b.data = append(b.data, p...)
	return len(p), nil
}

// Inspect dimensions before allocating pixels. Decode only the first frame of
// animated originals; animation and metadata remain in the explicit download.
func decodeThumbnailSource(r io.ReadSeeker, mediaType string) (image.Image, error) {
	var config image.Config
	var err error
	switch strings.ToLower(mediaType) {
	case "image/heic", "image/heif":
		config, err = heic.DecodeConfig(r)
	case "image/avif":
		config, err = avif.DecodeConfig(r)
	default:
		config, _, err = image.DecodeConfig(r)
	}
	if err != nil {
		return nil, err
	}
	if config.Width < 1 || config.Height < 1 || int64(config.Width)*int64(config.Height) > maxRenderedPixels {
		return nil, ErrTooLarge
	}
	if _, err := r.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	switch strings.ToLower(mediaType) {
	case "image/heic", "image/heif":
		return heic.Decode(r, heic.Options{AutoRotate: true, FrameSizeLimit: maxRenderedPixels, Threads: 1})
	case "image/avif":
		return avif.Decode(r, avif.Options{AutoRotate: true, FrameSizeLimit: maxRenderedPixels, MaxFrames: 1})
	default:
		img, _, err := image.Decode(r)
		return img, err
	}
}

// Called only after the owner was checked through OpenFile, and with the
// decode slot held. No sliding expiration: reads never rewrite created_at.
func (s *Store) cachedImagePreview(ctx context.Context, id, variant string, now time.Time) (*os.File, time.Time, error) {
	var seconds, size int64
	err := s.db.QueryRowContext(ctx, "SELECT created_at,size FROM image_preview_cache WHERE message_id=? AND variant=?", id, variant).Scan(&seconds, &size)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, time.Time{}, nil
	}
	if err != nil {
		return nil, time.Time{}, err
	}
	created := time.Unix(seconds, 0).UTC()
	path := filepath.Join(s.blobsDir, id+previewSuffix(variant))
	if !now.Before(created.Add(previewLifetime)) || created.After(now.Add(time.Minute)) {
		return nil, time.Time{}, s.removeImagePreview(ctx, id, variant)
	}
	file, err := os.Open(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, time.Time{}, s.removeImagePreview(ctx, id, variant)
	}
	if err != nil {
		return nil, time.Time{}, err
	}
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() != size || size > MaxImageBytes || variant == "thumbnail" && size > thumbnailBytes {
		file.Close()
		if err != nil {
			return nil, time.Time{}, err
		}
		return nil, time.Time{}, s.removeImagePreview(ctx, id, variant)
	}
	return file, created, nil
}

// The writer reservation fences rename/metadata publication against recall.
// A deletion that starts during decode either wins here or unlinks everything
// after this transaction; it can never leave a resurrected cache file behind.
func (s *Store) publishImagePreview(ctx context.Context, id, variant string, data []byte, now time.Time) error {
	path := filepath.Join(s.blobsDir, id+previewSuffix(variant))
	part := strings.TrimSuffix(path, ".jpg") + ".part"
	if err := os.WriteFile(part, data, 0o600); err != nil {
		return err
	}
	defer os.Remove(part)
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var live bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM messages m JOIN timelines t ON t.id=m.timeline_id
		WHERE m.id=? AND m.kind='file' AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=m.id))`, id).Scan(&live); err != nil {
		return err
	}
	if !live {
		return ErrNotFound
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, id+".blob")); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return ErrNotFound
		}
		return err
	}
	if err := os.Rename(part, path); err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO image_preview_cache(message_id,variant,created_at,size) VALUES(?,?,?,?)
		ON CONFLICT(message_id,variant) DO UPDATE SET created_at=excluded.created_at,size=excluded.size`, id, variant, now.Unix(), len(data))
	if err == nil {
		err = tx.Commit()
	}
	if err != nil {
		os.Remove(path)
	}
	return err
}

func (s *Store) removeImagePreview(ctx context.Context, id, variant string) error {
	if err := os.Remove(filepath.Join(s.blobsDir, id+previewSuffix(variant))); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	_, err := s.db.ExecContext(ctx, "DELETE FROM image_preview_cache WHERE message_id=? AND variant=?", id, variant)
	return err
}

func (s *Store) pruneImagePreviews(ctx context.Context, now time.Time) error {
	select {
	case s.rendering <- struct{}{}:
		defer func() { <-s.rendering }()
	case <-ctx.Done():
		return ctx.Err()
	}
	return s.pruneImagePreviewsLocked(ctx, now, previewDiskBytes, previewDiskEntries)
}

func (s *Store) pruneImagePreviewsLocked(ctx context.Context, now time.Time, maxBytes int64, maxEntries int) error {
	rows, err := s.db.QueryContext(ctx, "SELECT message_id,variant,created_at,size FROM image_preview_cache ORDER BY created_at,message_id,variant")
	if err != nil {
		return err
	}
	type entry struct {
		id, variant   string
		created, size int64
	}
	var entries []entry
	var total int64
	for rows.Next() {
		var e entry
		if err := rows.Scan(&e.id, &e.variant, &e.created, &e.size); err != nil {
			rows.Close()
			return err
		}
		entries = append(entries, e)
		total += e.size
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return err
	}
	count := len(entries)
	for _, e := range entries {
		expired := !now.Before(time.Unix(e.created, 0).Add(previewLifetime)) || time.Unix(e.created, 0).After(now.Add(time.Minute))
		if expired || total > maxBytes || count > maxEntries {
			if err := s.removeImagePreview(ctx, e.id, e.variant); err != nil {
				return err
			}
			total -= e.size
			count--
		}
	}
	return nil
}

// Recover unindexed renderings and thumbnails using their original timestamps;
// restarting/upgrading must not grant an old preview another two months.
func (s *Store) adoptImagePreviews(ctx context.Context, now time.Time) error {
	entries, err := os.ReadDir(s.blobsDir)
	if err != nil {
		return err
	}
	for _, e := range entries {
		variant := "preview"
		id, ok := strings.CutSuffix(e.Name(), ".preview.jpg")
		if !ok {
			variant = "thumbnail"
			id, ok = strings.CutSuffix(e.Name(), ".thumbnail.jpg")
		}
		if !ok || !validID(id) || !e.Type().IsRegular() {
			continue
		}
		info, err := e.Info()
		if err != nil {
			return err
		}
		if info.Size() <= 0 || info.Size() > MaxImageBytes || variant == "thumbnail" && info.Size() > thumbnailBytes {
			if err := s.removeImagePreview(ctx, id, variant); err != nil {
				return err
			}
			continue
		}
		_, err = s.db.ExecContext(ctx, `INSERT OR IGNORE INTO image_preview_cache(message_id,variant,created_at,size)
			SELECT id,?,?,? FROM messages WHERE id=?`, variant, info.ModTime().Unix(), info.Size(), id)
		if err != nil {
			return err
		}
	}
	return s.pruneImagePreviews(ctx, now)
}

func (s *server) thumbnailFile(w http.ResponseWriter, r *http.Request) {
	now := s.now().UTC().Truncate(time.Second)
	file, expires, err := s.store.OpenThumbnail(r.Context(), r.PathValue("message_id"), now)
	if err != nil {
		s.fileError(w, err)
		return
	}
	defer file.Close()
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("X-Ferry-Preview-Expires-At", expires.UTC().Format(time.RFC3339))
	w.Header().Set("X-Ferry-Preview-Max-Age", strconv.FormatInt(max(0, int64(expires.Sub(now)/time.Second)), 10))
	http.ServeContent(w, r, "", time.Time{}, file)
}

// Validate a bounded inventory across ALL timelines. Newest-page watermarks
// intentionally skip old recalls and a removed timeline has no feed, so
// neither can reconcile a persistent cache on its own.
func (s *server) validateImagePreviews(w http.ResponseWriter, r *http.Request) {
	if !hasMediaType(r.Header.Get("Content-Type"), "application/json") {
		writeError(w, 415, "unsupported_media_type", "Content-Type must be application/json")
		return
	}
	var ids []string
	err := decodeStrictObject(http.MaxBytesReader(w, r.Body, 16<<10), map[string]func(*json.Decoder) error{
		"ids": func(d *json.Decoder) error { return d.Decode(&ids) },
	})
	var tooLarge *http.MaxBytesError
	if errors.As(err, &tooLarge) {
		writeError(w, 413, "payload_too_large", "request body is too large")
		return
	}
	if err != nil || ids == nil || len(ids) > previewValidationBatch {
		writeError(w, 400, "invalid_request", "ids must be an array of at most 256 message IDs")
		return
	}
	for _, id := range ids {
		if !validID(id) {
			writeError(w, 400, "invalid_request", "invalid message ID")
			return
		}
	}
	live, err := s.validImagePreviews(r.Context(), ids)
	if err != nil {
		s.internalError(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"valid_ids": live})
}

func (s *server) validImagePreviews(ctx context.Context, ids []string) ([]string, error) {
	valid := make([]string, 0, len(ids))
	if len(ids) == 0 {
		return valid, nil
	}
	args := make([]any, len(ids))
	marks := make([]string, len(ids))
	for i, id := range ids {
		args[i] = id
		marks[i] = "?"
	}
	rows, err := s.store.db.QueryContext(ctx, `SELECT m.id,m.file_size FROM messages m JOIN timelines t ON t.id=m.timeline_id
		WHERE m.id IN (`+strings.Join(marks, ",")+`) AND m.kind='file' AND substr(lower(m.media_type),1,6)='image/'
		AND m.file_size>0 AND ((m.file_presentation='image' AND m.file_size<=67108864)
			OR (m.file_presentation IS NULL AND m.file_size<=8388608))
		AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=m.id)`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id string
		var size int64
		if err := rows.Scan(&id, &size); err != nil {
			return nil, err
		}
		info, err := os.Lstat(filepath.Join(s.store.blobsDir, id+".blob"))
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return nil, err
		}
		if info.Mode().IsRegular() && info.Size() == size {
			valid = append(valid, id)
		}
	}
	return valid, rows.Err()
}
