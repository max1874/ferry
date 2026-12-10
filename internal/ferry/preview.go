package ferry

import (
	"bytes"
	"context"
	"fmt"
	"image/jpeg"
	"io"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/gen2brain/h265/heic"
)

// Of the major browsers only Safari decodes HEIC and HEIF (caniuse.com/heic),
// the format an iPhone takes photos in. The Web app shows a JPEG rendering of
// them instead, made on first view and kept beside the original; downloads
// still serve the original.
var renderedTypes = map[string]bool{"image/heic": true, "image/heif": true}

// The clients' own decode bound. Larger HEIC originals stay download-only rather
// than costing the server gigabytes of RAM for a preview.
const maxRenderedPixels = 64_000_000

// The files a message owns in the blobs directory, keyed by its id: the
// original and the rendering, finished or interrupted.
var blobSuffixes = []string{".blob", ".preview.jpg", ".preview.part", ".thumbnail.jpg", ".thumbnail.part"}

func blobOwner(name string) (string, bool) {
	for _, suffix := range blobSuffixes {
		if id, ok := strings.CutSuffix(name, suffix); ok && validID(id) {
			return id, true
		}
	}
	return "", false
}

// OpenPreview opens what a browser can display for an image message, with its
// media type: the rendering for HEIC and HEIF, the original for other images.
// Other files have no preview, so none is ever served inline.
func (s *Store) OpenPreview(ctx context.Context, id string) (string, *os.File, error) {
	message, original, err := s.OpenFile(ctx, id)
	if err != nil {
		return "", nil, err
	}
	mediaType := message.File.MediaType
	if !strings.HasPrefix(mediaType, "image/") || message.File.Presentation == ImagePresentationFile {
		original.Close()
		return "", nil, ErrNotFound
	}
	if !renderedTypes[mediaType] {
		return mediaType, original, nil
	}
	defer original.Close()
	rendering, err := s.render(ctx, id, original)
	return "image/jpeg", rendering, err
}

func (s *Store) render(ctx context.Context, id string, original io.ReadSeeker) (*os.File, error) {
	select {
	case s.rendering <- struct{}{}:
		defer func() { <-s.rendering }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	now := time.Now()
	if file, _, err := s.cachedImagePreview(ctx, id, "preview", now); err != nil || file != nil {
		return file, err
	}
	config, err := heic.DecodeConfig(original)
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	if config.Width < 1 || config.Height < 1 || int64(config.Width)*int64(config.Height) > maxRenderedPixels {
		return nil, ErrNotFound
	}
	if _, err := original.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	img, err := heic.Decode(original, heic.Options{AutoRotate: true, FrameSizeLimit: maxRenderedPixels, Threads: 1})
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	var encoded boundedRendering
	if err := jpeg.Encode(&encoded, img, &jpeg.Options{Quality: 85}); err != nil {
		return nil, err
	}
	if err := s.publishImagePreview(ctx, id, "preview", encoded.Bytes(), now); err != nil {
		return nil, err
	}
	if err := s.pruneImagePreviewsLocked(ctx, now, previewDiskBytes, previewDiskEntries); err != nil {
		return nil, err
	}
	return os.Open(filepath.Join(s.blobsDir, id+".preview.jpg"))
}

type boundedRendering struct{ bytes.Buffer }

func (b *boundedRendering) Write(p []byte) (int, error) {
	if int64(len(p)) > MaxImageBytes-int64(b.Len()) {
		return 0, ErrTooLarge
	}
	return b.Buffer.Write(p)
}
