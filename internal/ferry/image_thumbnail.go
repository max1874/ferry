package ferry

import (
	"bufio"
	"bytes"
	"context"
	"database/sql"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	"image/color"
	_ "image/gif"
	"image/jpeg"
	_ "image/png"
	"io"
	"math"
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
	thumbnailPixels               = 1024 * 768
	thumbnailEdge                 = 2048
	thumbnailBytes                = 384 << 10
	previewLifetime               = 60 * 24 * time.Hour
	previewDiskBytes        int64 = 512 << 20
	previewDiskEntries            = 4096
	previewValidationBatch        = 256
	legacyImagePreviewBytes       = 8 << 20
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
	limit := int64(legacyImagePreviewBytes)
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

func (s *Store) OpenThumbnail(ctx context.Context, id string, now time.Time) (*os.File, time.Time, error) {
	return s.openThumbnail(ctx, id, func() time.Time { return now })
}

func (s *Store) openThumbnail(ctx context.Context, id string, now func() time.Time) (*os.File, time.Time, error) {
	message, original, err := s.OpenFile(ctx, id)
	if err != nil {
		return nil, time.Time{}, err
	}
	defer original.Close()
	if !imagePreviewEligible(message.File) {
		return nil, time.Time{}, ErrNotFound
	}
	file, created, err := s.openImagePreview(ctx, id, "thumbnail", now, func() ([]byte, error) {
		return makeThumbnail(original, message.File.MediaType)
	})
	if err != nil {
		return nil, time.Time{}, err
	}
	return file, created.Add(previewLifetime), nil
}

func (s *Store) openImagePreview(ctx context.Context, id, variant string, now func() time.Time, generate func() ([]byte, error)) (*os.File, time.Time, error) {
	if file, created, err := s.cachedImagePreview(ctx, id, variant, now()); err != nil || file != nil {
		return file, created, err
	}
	select {
	case s.rendering <- struct{}{}:
		defer func() { <-s.rendering }()
	case <-ctx.Done():
		return nil, time.Time{}, ctx.Err()
	}
	if file, created, err := s.cachedImagePreview(ctx, id, variant, now()); err != nil || file != nil {
		return file, created, err
	}
	if err := ctx.Err(); err != nil {
		return nil, time.Time{}, err
	}
	// Once decoding starts, keep its result even if the reader disconnects.
	work := context.WithoutCancel(ctx)
	data, err := generate()
	if err != nil {
		return nil, time.Time{}, err
	}
	created, err := s.publishImagePreview(work, id, variant, data, now)
	if err != nil {
		return nil, time.Time{}, err
	}
	if err := s.pruneImagePreviews(work, created); err != nil {
		return nil, time.Time{}, err
	}
	if err := ctx.Err(); err != nil {
		return nil, time.Time{}, err
	}
	file, err := os.Open(filepath.Join(s.blobsDir, id+previewSuffix(variant)))
	if errors.Is(err, os.ErrNotExist) {
		return nil, time.Time{}, ErrNotFound
	}
	return file, created, err
}

func makeThumbnail(original io.ReadSeeker, mediaType string) ([]byte, error) {
	img, format, profile, err := decodeThumbnailSource(original, mediaType)
	if err != nil {
		return nil, fmt.Errorf("%w: image thumbnail unavailable", ErrNotFound)
	}
	b := img.Bounds()
	if !withinRenderLimit(b.Dx(), b.Dy(), renderedPixelLimit(img.ColorModel())) {
		return nil, ErrNotFound
	}
	width, height := thumbnailSize(b.Dx(), b.Dy())
	small := image.NewRGBA(image.Rect(0, 0, width, height))
	draw.Draw(small, small.Bounds(), &image.Uniform{color.White}, image.Point{}, draw.Src)
	draw.ApproxBiLinear.Scale(small, small.Bounds(), img, b, draw.Over, nil)
	if format == "jpeg" {
		small = orientThumbnail(small, jpegOrientation(original))
	}
	// Released clients refuse a thumbnail above thumbnailBytes, so a busy picture costs quality, not its preview.
	for _, quality := range []int{72, 60, 45, 30} {
		var encoded thumbnailBuffer
		err := jpeg.Encode(&encoded, small, &jpeg.Options{Quality: quality})
		if err != nil && !errors.Is(err, ErrTooLarge) {
			return nil, err
		}
		if marked := withICC(encoded.data, profile); err == nil && len(marked) <= thumbnailBytes {
			return marked, nil
		}
	}
	return nil, ErrTooLarge
}

// thumbnailSize keeps the aspect ratio within thumbnailPixels and thumbnailEdge, so a phone screenshot
// keeps enough width for a bubble at 3x instead of shrinking to its long edge.
func thumbnailSize(width, height int) (int, int) {
	scale := min(1, math.Sqrt(float64(thumbnailPixels)/float64(width)/float64(height)),
		float64(thumbnailEdge)/float64(max(width, height)))
	return max(1, int(float64(width)*scale)), max(1, int(float64(height)*scale))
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
func decodeThumbnailSource(r io.ReadSeeker, mediaType string) (image.Image, string, []byte, error) {
	reader := bufio.NewReader(r)
	genericAVIF := hasGenericAVIFBrand(reader)
	config, format, err := image.DecodeConfig(reader)
	// The HEIC registration also accepts generic MIAF brands and can report
	// "heic" for a config it obtained from the AVIF decoder.
	if genericAVIF {
		format = "avif"
	}
	// Preserve direct ISO BMFF decoding for files whose brand is not registered.
	if errors.Is(err, image.ErrFormat) {
		if _, err := r.Seek(0, io.SeekStart); err != nil {
			return nil, "", nil, err
		}
		switch strings.ToLower(mediaType) {
		case "image/heic", "image/heif":
			config, err = heic.DecodeConfig(r)
			format = "heic"
		case "image/avif":
			config, err = avif.DecodeConfig(r)
			format = "avif"
		}
	}
	if err != nil {
		return nil, "", nil, err
	}
	limit := renderedPixelLimit(config.ColorModel)
	if !withinRenderLimit(config.Width, config.Height, limit) {
		return nil, "", nil, ErrTooLarge
	}
	if _, err := r.Seek(0, io.SeekStart); err != nil {
		return nil, "", nil, err
	}
	var img image.Image
	var profile []byte
	switch format {
	case "heic":
		img, profile, err = decodeHEIC(r, limit)
	case "avif":
		var info avif.ColorInfo
		img, info, err = avif.DecodeColor(r, avif.Options{AutoRotate: true, FrameSizeLimit: limit, MaxFrames: 1})
		profile = bytes.Clone(info.ICCP)
	default:
		if img, _, err = image.Decode(r); err == nil {
			if _, err = r.Seek(0, io.SeekStart); err == nil {
				profile = sourceICC(r, format)
			}
		}
	}
	return img, format, profile, err
}

func hasGenericAVIFBrand(r *bufio.Reader) bool {
	header, err := r.Peek(12)
	if err != nil || string(header[4:8]) != "ftyp" || (string(header[8:12]) != "mif1" && string(header[8:12]) != "msf1") {
		return false
	}
	size := binary.BigEndian.Uint32(header)
	if size < 16 || size > 4096 {
		return false
	}
	brands, err := r.Peek(int(size))
	if err != nil {
		return false
	}
	var avif bool
	for i := 16; i+4 <= len(brands); i += 4 {
		switch string(brands[i : i+4]) {
		case "heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs":
			return false
		case "avif", "avis":
			avif = true
		}
	}
	return avif
}

// Hold the catalog connection until the file is open so publication and prune
// cannot replace the file between reading its metadata and opening it.
func (s *Store) cachedImagePreview(ctx context.Context, id, variant string, now time.Time) (*os.File, time.Time, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT created_at,size FROM image_preview_cache WHERE message_id=? AND variant=?", id, variant)
	if err != nil {
		return nil, time.Time{}, err
	}
	defer rows.Close()
	if !rows.Next() {
		return nil, time.Time{}, rows.Err()
	}
	var seconds, size int64
	if err := rows.Scan(&seconds, &size); err != nil {
		return nil, time.Time{}, err
	}
	created := time.Unix(seconds, 0).UTC()
	path := filepath.Join(s.blobsDir, id+previewSuffix(variant))
	if !now.Before(created.Add(previewLifetime)) || created.After(now.Add(time.Minute)) {
		return nil, time.Time{}, nil
	}
	file, err := os.Open(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, time.Time{}, nil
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
		return nil, time.Time{}, nil
	}
	return file, created, nil
}

// The writer reservation fences rename/metadata publication against recall.
// A deletion that starts during decode either wins here or unlinks everything
// after this transaction; it can never leave a resurrected cache file behind.
func (s *Store) publishImagePreview(ctx context.Context, id, variant string, data []byte, now func() time.Time) (time.Time, error) {
	path := filepath.Join(s.blobsDir, id+previewSuffix(variant))
	part := strings.TrimSuffix(path, ".jpg") + ".part"
	if err := os.WriteFile(part, data, 0o600); err != nil {
		return time.Time{}, err
	}
	defer os.Remove(part)
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return time.Time{}, err
	}
	defer tx.Rollback()
	at := now().UTC().Truncate(time.Second)
	var created string
	var retention int64
	err = tx.QueryRowContext(ctx, `SELECT m.created_at, COALESCE(t.retention_seconds,0) FROM messages m JOIN timelines t ON t.id=m.timeline_id
		WHERE m.id=? AND m.kind='file' AND (m.expires_at IS NULL OR m.expires_at>?)
		AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=m.id)`, id, at.Format(expiresAtLayout)).Scan(&created, &retention)
	if errors.Is(err, sql.ErrNoRows) {
		return time.Time{}, ErrNotFound
	}
	if err != nil {
		return time.Time{}, err
	}
	if retention > 0 && created < retentionCutoff(at, retention) {
		return time.Time{}, ErrNotFound
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, id+".blob")); err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return time.Time{}, ErrNotFound
		}
		return time.Time{}, err
	}
	if err := os.Rename(part, path); err != nil {
		return time.Time{}, err
	}
	_, err = tx.ExecContext(ctx, `INSERT INTO image_preview_cache(message_id,variant,created_at,size) VALUES(?,?,?,?)
		ON CONFLICT(message_id,variant) DO UPDATE SET created_at=excluded.created_at,size=excluded.size`, id, variant, at.Unix(), len(data))
	if err == nil {
		err = tx.Commit()
	}
	if err != nil {
		os.Remove(path)
	}
	return at, err
}

func (s *Store) removeImagePreview(ctx context.Context, db interface {
	ExecContext(context.Context, string, ...any) (sql.Result, error)
}, id, variant string) error {
	if err := os.Remove(filepath.Join(s.blobsDir, id+previewSuffix(variant))); err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	_, err := db.ExecContext(ctx, "DELETE FROM image_preview_cache WHERE message_id=? AND variant=?", id, variant)
	return err
}

func (s *Store) pruneImagePreviews(ctx context.Context, now time.Time) error {
	return s.pruneImagePreviewsToBudget(ctx, now, previewDiskBytes, previewDiskEntries)
}

func (s *Store) pruneImagePreviewsToBudget(ctx context.Context, now time.Time, maxBytes int64, maxEntries int) error {
	// Keep the inventory and unlinks under the same reservation as publication.
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, "SELECT message_id,variant,created_at,size FROM image_preview_cache ORDER BY created_at,message_id,variant")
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
			if err := s.removeImagePreview(ctx, tx, e.id, e.variant); err != nil {
				return err
			}
			total -= e.size
			count--
		}
	}
	return tx.Commit()
}

// Renderings and thumbnails written before profiles were kept (Ferry 1.0.8 and older) show wide-gamut
// photos washed out, and thumbnails were smaller; they are dropped once and rendered again on demand.
const profiledPreviewsTask = "image_previews_profiled"

// Recover unindexed renderings and thumbnails using their original timestamps;
// restarting/upgrading must not grant an old preview another two months.
func (s *Store) adoptImagePreviews(ctx context.Context, now time.Time) error {
	var profiled int
	if err := s.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM maintenance WHERE task=?", profiledPreviewsTask).Scan(&profiled); err != nil {
		return err
	}
	entries, err := os.ReadDir(s.blobsDir)
	if err != nil {
		return err
	}
	if profiled == 0 {
		for _, e := range entries {
			if id, ok := strings.CutSuffix(e.Name(), ".preview.jpg"); ok && validID(id) {
				err = s.removeImagePreview(ctx, s.db, id, "preview")
			} else if id, ok := strings.CutSuffix(e.Name(), ".thumbnail.jpg"); ok && validID(id) {
				err = s.removeImagePreview(ctx, s.db, id, "thumbnail")
			}
			if err != nil {
				return err
			}
		}
		if _, err := s.db.ExecContext(ctx, `DELETE FROM image_preview_cache`); err != nil {
			return err
		}
		_, err = s.db.ExecContext(ctx, `INSERT INTO maintenance (task, ran_at) VALUES (?, ?)`,
			profiledPreviewsTask, now.UTC().Format(time.RFC3339Nano))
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
			if err := s.removeImagePreview(ctx, s.db, id, variant); err != nil {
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
	w.Header().Set("Cache-Control", "no-store")
	file, expires, err := s.store.openThumbnail(r.Context(), r.PathValue("message_id"), s.now)
	if err != nil {
		s.fileError(w, err)
		return
	}
	defer file.Close()
	now := s.now().UTC().Truncate(time.Second)
	w.Header().Set("Content-Type", "image/jpeg")
	w.Header().Set("X-Ferry-Preview-Expires-At", expires.UTC().Format(time.RFC3339))
	remaining := min(previewLifetime, max(0, expires.Sub(now)))
	w.Header().Set("X-Ferry-Preview-Max-Age", strconv.FormatInt(int64(remaining/time.Second), 10))
	// Clients persist only marked thumbnails, so one saved from an older server is not kept after the upgrade.
	w.Header().Set("X-Ferry-Thumbnail-Format", "2")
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
	args = append(args, ImagePresentationImage, MaxImageBytes, legacyImagePreviewBytes)
	rows, err := s.store.db.QueryContext(ctx, `SELECT m.id,m.file_size FROM messages m JOIN timelines t ON t.id=m.timeline_id
		WHERE m.id IN (`+strings.Join(marks, ",")+`) AND m.kind='file' AND substr(lower(m.media_type),1,6)='image/'
		AND m.file_size>0 AND ((m.file_presentation=? AND m.file_size<=?)
			OR (m.file_presentation IS NULL AND m.file_size<=?))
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
