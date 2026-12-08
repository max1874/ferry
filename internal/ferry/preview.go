package ferry

import (
	"context"
	"errors"
	"fmt"
	"image/jpeg"
	"io"
	"os"
	"path/filepath"
	"strings"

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
var blobSuffixes = []string{".blob", ".preview.jpg", ".preview.part"}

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
	path := filepath.Join(s.blobsDir, id+".preview.jpg")
	if file, err := os.Open(path); err == nil {
		return file, nil
	}
	// A 48-megapixel photo decodes into about 200 MB, so one at a time. Holding
	// the slot also makes the fixed .part name safe.
	select {
	case s.rendering <- struct{}{}:
		defer func() { <-s.rendering }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	if file, err := os.Open(path); err == nil {
		return file, nil
	}
	config, err := heic.DecodeConfig(original)
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	if int64(config.Width)*int64(config.Height) > maxRenderedPixels {
		return nil, ErrNotFound
	}
	if _, err := original.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	img, err := heic.Decode(original, heic.Options{AutoRotate: true})
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	part := filepath.Join(s.blobsDir, id+".preview.part")
	file, err := os.OpenFile(part, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return nil, fmt.Errorf("create preview: %w", err)
	}
	err = jpeg.Encode(file, img, &jpeg.Options{Quality: 85})
	if closeErr := file.Close(); err == nil {
		err = closeErr
	}
	if err == nil {
		err = os.Rename(part, path)
	}
	if err != nil {
		os.Remove(part)
		return nil, fmt.Errorf("write preview: %w", err)
	}
	// A recall finishing during the render removed the original and may have
	// run before the rename; its photo must not stay behind.
	if _, err := os.Stat(filepath.Join(s.blobsDir, id+".blob")); errors.Is(err, os.ErrNotExist) {
		os.Remove(path)
		return nil, ErrNotFound
	}
	return os.Open(path)
}
