package ferry

import (
	"bytes"
	"context"
	"fmt"
	"image"
	"image/color"
	"image/jpeg"
	"io"
	"os"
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

// Use the existing 8-bit RGBA allocation budget for wide color models too.
func renderedPixelLimit(model color.Model) int {
	switch model {
	case color.RGBA64Model, color.NRGBA64Model:
		return maxRenderedPixels / 2
	default:
		return maxRenderedPixels
	}
}

func withinRenderLimit(width, height, limit int) bool {
	return width > 0 && height > 0 && width <= limit/height
}

// decodeHEIC returns the picture and its ICC profile, if the file has one.
func decodeHEIC(original io.Reader, limit int) (image.Image, []byte, error) {
	img, info, err := heic.DecodeColor(original, heic.Options{AutoRotate: true, FrameSizeLimit: limit, Threads: 1})
	return img, bytes.Clone(info.ICCP), err
}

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
	return s.openPreview(ctx, id, time.Now)
}

func (s *Store) openPreview(ctx context.Context, id string, now func() time.Time) (string, *os.File, error) {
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
	rendering, _, err := s.openImagePreview(ctx, id, "preview", now, func() ([]byte, error) {
		return render(id, original)
	})
	return "image/jpeg", rendering, err
}

func render(id string, original io.ReadSeeker) ([]byte, error) {
	config, err := heic.DecodeConfig(original)
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	limit := renderedPixelLimit(config.ColorModel)
	if !withinRenderLimit(config.Width, config.Height, limit) {
		return nil, ErrNotFound
	}
	if _, err := original.Seek(0, io.SeekStart); err != nil {
		return nil, err
	}
	img, profile, err := decodeHEIC(original, limit)
	if err != nil {
		return nil, fmt.Errorf("decode %s: %w", id, err)
	}
	b := img.Bounds()
	if !withinRenderLimit(b.Dx(), b.Dy(), renderedPixelLimit(img.ColorModel())) {
		return nil, ErrNotFound
	}
	var encoded boundedRendering
	if err := jpeg.Encode(&encoded, img, &jpeg.Options{Quality: 85}); err != nil {
		return nil, err
	}
	rendering := withICC(encoded.Bytes(), profile)
	if int64(len(rendering)) > MaxImageBytes {
		return nil, ErrTooLarge
	}
	return rendering, nil
}

type boundedRendering struct{ bytes.Buffer }

func (b *boundedRendering) Write(p []byte) (int, error) {
	if int64(len(p)) > MaxImageBytes-int64(b.Len()) {
		return 0, ErrTooLarge
	}
	return b.Buffer.Write(p)
}
