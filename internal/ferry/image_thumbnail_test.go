package ferry

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"hash/crc32"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/gen2brain/gav1d/avif"
	"github.com/gen2brain/h265/heic"
)

func thumbnailPNG(t *testing.T, w, h int) []byte {
	t.Helper()
	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for y := 0; y < h; y++ {
		for x := 0; x < w; x++ {
			img.SetRGBA(x, y, color.RGBA{uint8(x), uint8(y), uint8(x + y), 255})
		}
	}
	var data bytes.Buffer
	if err := png.Encode(&data, img); err != nil {
		t.Fatal(err)
	}
	return data.Bytes()
}

func thumbnailMessage(t *testing.T, s *Store, ctx context.Context, d Device, data []byte, typ string) Message {
	t.Helper()
	m, err := s.CreateFileForDevice(ctx, d, "original.photo", typ, bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func TestThumbnailSmallPersistentAndOriginalUnchanged(t *testing.T) {
	a := newLifecycleApp(t)
	original := thumbnailPNG(t, 1600, 900)
	m := thumbnailMessage(t, a.store, t.Context(), a.dev.Device, original, "image/png")
	path := m.File.DownloadURL + "/thumbnail"
	first := a.call("GET", path, "", 200)
	if first.Header().Get("Content-Type") != "image/jpeg" || first.Header().Get("Cache-Control") != "no-store" {
		t.Fatal(first.Header())
	}
	if first.Header().Get("X-Ferry-Preview-Max-Age") != "5184000" || first.Header().Get("X-Ferry-Thumbnail-Format") != "2" {
		t.Fatal(first.Header())
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(first.Body.Bytes()))
	if err != nil || cfg.Width != 1182 || cfg.Height != 665 || first.Body.Len() > thumbnailBytes {
		t.Fatalf("thumbnail: %+v, %v, %d bytes", cfg, err, first.Body.Len())
	}
	stat, err := os.Stat(filepath.Join(a.store.blobsDir, m.ID+".thumbnail.jpg"))
	if err != nil {
		t.Fatal(err)
	}
	a.clock.advance(time.Hour)
	second := a.call("GET", path, "", 200)
	stat2, _ := os.Stat(filepath.Join(a.store.blobsDir, m.ID+".thumbnail.jpg"))
	if !bytes.Equal(first.Body.Bytes(), second.Body.Bytes()) || !stat.ModTime().Equal(stat2.ModTime()) {
		t.Fatal("cache hit rewrote thumbnail")
	}
	if first.Header().Get("X-Ferry-Preview-Expires-At") != second.Header().Get("X-Ferry-Preview-Expires-At") || second.Header().Get("X-Ferry-Preview-Max-Age") != "5180400" {
		t.Fatal("expiration slid", second.Header())
	}
	download := a.call("GET", m.File.DownloadURL, "", 200)
	if !bytes.Equal(original, download.Body.Bytes()) {
		t.Fatal("original changed")
	}
	if a.call("GET", "/api/v1/session", "", 200).Header().Get("X-Ferry-Image-Previews") != "1" {
		t.Fatal("capability missing")
	}
	a.callAs("", "GET", path, "", 401)
}

func TestThumbnailExpiryDiskBudgetAndRecall(t *testing.T) {
	s := openTestStore(t)
	d := syntheticDevice(t, s)
	now := time.Now().UTC().Truncate(time.Second)
	data := thumbnailPNG(t, 64, 32)
	m := thumbnailMessage(t, s, t.Context(), d, data, "image/png")
	read := func(id string, at time.Time) {
		t.Helper()
		file, _, err := s.OpenThumbnail(t.Context(), id, at)
		if err != nil {
			t.Fatal(err)
		}
		file.Close()
	}
	read(m.ID, now.Add(-previewLifetime))
	s.rendering <- struct{}{}
	ctx, cancel := context.WithTimeout(t.Context(), time.Second)
	defer cancel()
	err := s.pruneImagePreviews(ctx, now)
	<-s.rendering
	if err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, m.ID+".thumbnail.jpg")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("expired preview retained", err)
	}
	if _, f, err := s.OpenFile(t.Context(), m.ID); err != nil {
		t.Fatal(err)
	} else {
		f.Close()
	}
	read(m.ID, now)
	other := thumbnailMessage(t, s, t.Context(), d, data, "image/png")
	read(other.ID, now.Add(time.Second))
	if err := s.pruneImagePreviewsToBudget(t.Context(), now.Add(2*time.Second), previewDiskBytes, 1); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, m.ID+".thumbnail.jpg")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("oldest budget entry retained", err)
	}
	read(m.ID, now.Add(3*time.Second))
	if err := s.RetractMessage(t.Context(), d.ID, m.ID); err != nil {
		t.Fatal(err)
	}
	for _, suffix := range blobSuffixes {
		if _, err := os.Stat(filepath.Join(s.blobsDir, m.ID+suffix)); !errors.Is(err, os.ErrNotExist) {
			t.Fatal("recall retained", suffix, err)
		}
	}
	// This is the publication boundary reached by a decode finishing after recall.
	if _, err := s.publishImagePreview(t.Context(), m.ID, "thumbnail", data, time.Now); !errors.Is(err, ErrNotFound) {
		t.Fatal("late publication", err)
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, m.ID+".thumbnail.jpg")); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("late thumbnail resurrected")
	}
	var count int
	if err := s.db.QueryRow("SELECT count(*) FROM image_preview_cache WHERE message_id=?", m.ID).Scan(&count); err != nil || count != 0 {
		t.Fatal("metadata not cascaded", count, err)
	}
}

func TestThumbnailValidationReconcilesEveryTimelineAndPendingDeletes(t *testing.T) {
	a := newLifecycleApp(t)
	ctx := addSyntheticRoom(t, a.store, "Photos")
	data := thumbnailPNG(t, 32, 16)
	live := thumbnailMessage(t, a.store, t.Context(), a.dev.Device, data, "image/png")
	foreign := thumbnailMessage(t, a.store, ctx, a.dev.Device, data, "image/png")
	gone := thumbnailMessage(t, a.store, t.Context(), a.dev.Device, data, "image/png")
	pending := thumbnailMessage(t, a.store, ctx, a.dev.Device, data, "image/png")
	downgraded := thumbnailMessage(t, a.store, t.Context(), a.dev.Device, data, "image/png")
	if _, err := a.store.db.Exec("UPDATE messages SET file_presentation='file' WHERE id=?", downgraded.ID); err != nil {
		t.Fatal(err)
	}
	if err := a.store.RetractMessage(t.Context(), a.dev.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := a.store.db.Exec("INSERT INTO retractions(message_id,timeline_id) VALUES(?,?)", pending.ID, timelineID(ctx)); err != nil {
		t.Fatal(err)
	}
	ids := []string{live.ID, foreign.ID, gone.ID, pending.ID, downgraded.ID, strings.Repeat("e", 32)}
	check := func(want []string) {
		t.Helper()
		body, _ := json.Marshal(map[string]any{"ids": ids})
		w := a.call("POST", "/api/v1/image-previews/validate", string(body), 200)
		var result struct {
			Valid []string `json:"valid_ids"`
		}
		decodeResponse(t, w, &result)
		slices.Sort(result.Valid)
		slices.Sort(want)
		if !slices.Equal(result.Valid, want) {
			t.Fatalf("valid=%v want=%v", result.Valid, want)
		}
	}
	check([]string{live.ID, foreign.ID})
	a.call("GET", foreign.File.DownloadURL+"/thumbnail", "", 404)
	a.call("GET", scopeBase(timelineID(ctx))+foreign.File.DownloadURL[len("/api/v1"):]+"/thumbnail", "", 200)
	a.call("GET", downgraded.File.DownloadURL+"/thumbnail", "", 404)
	// A removed named timeline has no poll stream to replay, but inventory reconciliation still sees its absence.
	detail := catalogGet(t, a.h, a.dev.Token, timelineID(ctx))
	a.call("DELETE", catalogPath+"/"+timelineID(ctx), catalogPhrase("Delete timeline", detail.Revision), 200)
	check([]string{live.ID})
	if err := os.Remove(filepath.Join(a.store.blobsDir, live.ID+".blob")); err != nil {
		t.Fatal(err)
	}
	check(nil)
	for _, body := range []string{`{}`, `{"ids":null}`, `{"ids":["../bad"]}`, `{"ids":[],"extra":true}`, `{"ids":[],"ids":[]}`} {
		a.call("POST", "/api/v1/image-previews/validate", body, 400)
	}
	tooMany := make([]string, 257)
	for i := range tooMany {
		tooMany[i] = gone.ID
	}
	body, _ := json.Marshal(map[string]any{"ids": tooMany})
	a.call("POST", "/api/v1/image-previews/validate", string(body), 400)
	a.callAs("", "POST", "/api/v1/image-previews/validate", `{"ids":[]}`, 401)
}

func TestThumbnailStoredImagePolicy(t *testing.T) {
	for _, tc := range []struct {
		presentation string
		size         int64
		want         bool
	}{
		{"", 8 << 20, true}, {"", (8 << 20) + 1, false}, {"image", 64 << 20, true}, {"image", (64 << 20) + 1, false}, {"file", 123, false}, {"other", 123, false}, {"image", 0, false},
	} {
		if got := imagePreviewEligible(&FileInfo{MediaType: "image/png", Size: tc.size, Presentation: tc.presentation}); got != tc.want {
			t.Fatalf("%+v got %v", tc, got)
		}
	}
}

func TestThumbnailDecoderFormatsAndPixelBound(t *testing.T) {
	img := image.NewNRGBA(image.Rect(0, 0, 64, 32))
	for _, tc := range []struct {
		format string
		encode func(io.Writer) error
	}{
		{"heic", func(w io.Writer) error { return heic.Encode(w, img) }},
		{"avif", func(w io.Writer) error { return avif.Encode(w, img) }},
	} {
		t.Run(tc.format, func(t *testing.T) {
			var data bytes.Buffer
			if err := tc.encode(&data); err != nil {
				t.Fatal(err)
			}
			width, height := 64, 32
			if tc.format == "heic" {
				// Reuse the associated colr property's box and offsets for a quarter turn.
				i := bytes.Index(data.Bytes(), []byte("colrnclx"))
				if i < 0 {
					t.Fatal("missing HEIC color property")
				}
				copy(data.Bytes()[i:], "irot\x01")
				width, height = height, width
			}
			got, format, _, err := decodeThumbnailSource(bytes.NewReader(data.Bytes()), "image/png")
			if err != nil || format != tc.format || got.Bounds().Dx() != width || got.Bounds().Dy() != height {
				t.Fatalf("decode %s %v %v", format, got, err)
			}
		})
	}
	var widePNG bytes.Buffer
	if err := png.Encode(&widePNG, image.NewNRGBA64(image.Rect(0, 0, 1, 1))); err != nil {
		t.Fatal(err)
	}
	p := widePNG.Bytes()
	binary.BigEndian.PutUint32(p[16:20], 8000)
	binary.BigEndian.PutUint32(p[20:24], 4001)
	binary.BigEndian.PutUint32(p[29:33], crc32.ChecksumIEEE(p[12:29]))
	if _, _, _, err := decodeThumbnailSource(bytes.NewReader(p), "image/png"); !errors.Is(err, ErrTooLarge) {
		t.Fatal("16-bit raster size guard", err)
	}
	// Only the JPEG header is needed to reject an oversized 8-bit source.
	var jpegData bytes.Buffer
	if err := jpeg.Encode(&jpegData, img, nil); err != nil {
		t.Fatal(err)
	}
	j := jpegData.Bytes()
	for p := 2; p+8 < len(j); {
		if j[p] != 255 {
			break
		}
		marker := j[p+1]
		length := int(binary.BigEndian.Uint16(j[p+2:]))
		if marker == 0xc0 {
			binary.BigEndian.PutUint16(j[p+5:], 65535)
			binary.BigEndian.PutUint16(j[p+7:], 65535)
			break
		}
		p += 2 + length
	}
	if _, _, _, err := decodeThumbnailSource(bytes.NewReader(j), "image/jpeg"); !errors.Is(err, ErrTooLarge) {
		t.Fatal("pixel guard", err)
	}
}

func TestThumbnailOrientationAndCancellation(t *testing.T) {
	src := image.NewRGBA(image.Rect(0, 0, 2, 3))
	src.SetRGBA(0, 0, color.RGBA{255, 0, 0, 255})
	got := orientThumbnail(src, 6)
	if got.Bounds().Dx() != 3 || got.Bounds().Dy() != 2 || got.RGBAAt(2, 0).R != 255 {
		t.Fatal("EXIF rotation")
	}
	s := openTestStore(t)
	d := syntheticDevice(t, s)
	m := thumbnailMessage(t, s, t.Context(), d, thumbnailPNG(t, 32, 16), "image/png")
	s.rendering <- struct{}{}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if f, _, err := s.OpenThumbnail(ctx, m.ID, time.Now()); err == nil || f != nil {
		t.Fatal("cancelled decoder started", err)
	}
	<-s.rendering
}

func TestImagePreviewCacheKeepsFinishedDecodeAfterCancellation(t *testing.T) {
	s := openTestStore(t)
	d := syntheticDevice(t, s)
	img := image.NewRGBA(image.Rect(0, 0, 32, 16))
	var input bytes.Buffer
	if err := heic.Encode(&input, img); err != nil {
		t.Fatal(err)
	}
	m := thumbnailMessage(t, s, t.Context(), d, input.Bytes(), "image/heic")
	for _, variant := range []string{"thumbnail", "preview"} {
		t.Run(variant, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			file, _, err := s.openImagePreview(ctx, m.ID, variant, time.Now, func() ([]byte, error) {
				cancel()
				if variant == "thumbnail" {
					return makeThumbnail(bytes.NewReader(input.Bytes()), "image/heic")
				}
				return render(m.ID, bytes.NewReader(input.Bytes()))
			})
			if !errors.Is(err, context.Canceled) || file != nil {
				t.Fatalf("cancelled request: file=%v, err=%v", file, err)
			}
			s.rendering <- struct{}{}
			defer func() { <-s.rendering }()
			hit, stop := context.WithTimeout(t.Context(), time.Second)
			defer stop()
			if variant == "thumbnail" {
				file, _, err = s.OpenThumbnail(hit, m.ID, time.Now())
			} else {
				_, file, err = s.OpenPreview(hit, m.ID)
			}
			if err != nil {
				t.Fatalf("cached read with busy decoder: %v", err)
			}
			defer file.Close()
			if cfg, err := jpeg.DecodeConfig(file); err != nil || cfg.Width != 32 || cfg.Height != 16 {
				t.Fatalf("cached JPEG = %+v, %v", cfg, err)
			}
		})
	}
}

func TestImagePreviewPublicationRejectsDueMessageBeforeSweep(t *testing.T) {
	s := openTestStore(t)
	d := syntheticDevice(t, s)
	now := time.Now().UTC().Truncate(time.Second)
	expires := now.Add(time.Minute)
	data := thumbnailPNG(t, 32, 16)
	m := thumbnailMessage(t, s, t.Context(), d, data, "image/png")
	if _, err := s.db.Exec("UPDATE messages SET expires_at=? WHERE id=?", expires.Format(expiresAtLayout), m.ID); err != nil {
		t.Fatal(err)
	}
	file, _, err := s.openImagePreview(t.Context(), m.ID, "thumbnail", func() time.Time { return now }, func() ([]byte, error) {
		now = expires
		return makeThumbnail(bytes.NewReader(data), "image/png")
	})
	if file != nil || !errors.Is(err, ErrNotFound) {
		t.Fatalf("expired during generation: file=%v, err=%v", file, err)
	}
	if _, err := os.Stat(filepath.Join(s.blobsDir, m.ID+previewSuffix("thumbnail"))); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("expired message retained a thumbnail", err)
	}
}

func TestThumbnailStartupRecoversUnindexedDerivativeAndExpiresIt(t *testing.T) {
	dir := t.TempDir()
	s, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	d := syntheticDevice(t, s)
	original := thumbnailPNG(t, 32, 16)
	m := thumbnailMessage(t, s, t.Context(), d, original, "image/png")
	path := filepath.Join(s.blobsDir, m.ID+".thumbnail.jpg")
	if err := os.WriteFile(path, []byte("interrupted metadata publication"), 0600); err != nil {
		t.Fatal(err)
	}
	old := time.Now().Add(-previewLifetime - time.Hour)
	if err := os.Chtimes(path, old, old); err != nil {
		t.Fatal(err)
	}
	s.Close()
	s, err = OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("unindexed expired thumbnail retained", err)
	}
	_, file, err := s.OpenFile(t.Context(), m.ID)
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	bytes, err := io.ReadAll(file)
	if err != nil || !slices.Equal(bytes, original) {
		t.Fatal("recovery modified original", err)
	}
}
