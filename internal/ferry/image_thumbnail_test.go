package ferry

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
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
	if first.Header().Get("X-Ferry-Preview-Max-Age") != "5184000" {
		t.Fatal(first.Header())
	}
	cfg, err := jpeg.DecodeConfig(bytes.NewReader(first.Body.Bytes()))
	if err != nil || cfg.Width != 512 || cfg.Height != 288 || first.Body.Len() > thumbnailBytes {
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
	if err := s.pruneImagePreviews(t.Context(), now); err != nil {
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
	if err := s.pruneImagePreviewsLocked(t.Context(), now.Add(2*time.Second), previewDiskBytes, 1); err != nil {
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
	if err := s.publishImagePreview(t.Context(), m.ID, "thumbnail", data, now); !errors.Is(err, ErrNotFound) {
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
		typ    string
		encode func(io.Writer) error
	}{
		{"image/heic", func(w io.Writer) error { return heic.Encode(w, img) }},
		{"image/avif", func(w io.Writer) error { return avif.Encode(w, img) }},
	} {
		t.Run(tc.typ, func(t *testing.T) {
			var data bytes.Buffer
			if err := tc.encode(&data); err != nil {
				t.Fatal(err)
			}
			got, err := decodeThumbnailSource(bytes.NewReader(data.Bytes()), tc.typ)
			if err != nil || got.Bounds().Dx() != 64 || got.Bounds().Dy() != 32 {
				t.Fatalf("decode %v %v", got, err)
			}
		})
	}
	data := thumbnailPNG(t, 1, 1)
	binary.BigEndian.PutUint32(data[16:20], 64000001)
	// PNG DecodeConfig checks the CRC, so make a valid header with an excessive area.
	// The JPEG fixture below avoids decompressing any claimed huge bitmap.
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
	if _, err := decodeThumbnailSource(bytes.NewReader(j), "image/jpeg"); !errors.Is(err, ErrTooLarge) {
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
