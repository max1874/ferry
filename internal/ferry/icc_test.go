package ferry

import (
	"bufio"
	"bytes"
	"compress/zlib"
	"encoding/binary"
	"errors"
	"hash/crc32"
	"image"
	"image/jpeg"
	"image/png"
	"os"
	"path/filepath"
	"testing"

	"github.com/gen2brain/h265/heic"
)

// testProfile is a minimal well-formed ICC header with a body, as Display P3 is RGB and 536 bytes.
func testProfile(space string) []byte {
	p := make([]byte, 536)
	binary.BigEndian.PutUint32(p, uint32(len(p)))
	copy(p[16:20], space)
	copy(p[36:40], "acsp")
	for i := 128; i < len(p); i++ {
		p[i] = byte(i)
	}
	return p
}

func pngWithProfile(t *testing.T, img image.Image, profile []byte) []byte {
	t.Helper()
	var plain bytes.Buffer
	if err := png.Encode(&plain, img); err != nil {
		t.Fatal(err)
	}
	var z bytes.Buffer
	w := zlib.NewWriter(&z)
	w.Write(profile)
	w.Close()
	body := append([]byte("Display P3\x00\x00"), z.Bytes()...)
	chunk := binary.BigEndian.AppendUint32(nil, uint32(len(body)))
	chunk = append(chunk, "iCCP"...)
	chunk = append(chunk, body...)
	chunk = binary.BigEndian.AppendUint32(chunk, crc32.ChecksumIEEE(chunk[4:]))
	// The signature and IHDR (8 + 25 bytes) come first; iCCP must precede IDAT.
	data := plain.Bytes()
	return append(append(append([]byte{}, data[:33]...), chunk...), data[33:]...)
}

func embeddedProfile(t *testing.T, encoded []byte) []byte {
	t.Helper()
	if _, err := jpeg.DecodeConfig(bytes.NewReader(encoded)); err != nil {
		t.Fatal("marked JPEG no longer decodes:", err)
	}
	return jpegICC(bufio.NewReader(bytes.NewReader(encoded)))
}

func TestThumbnailsAndRenderingsKeepTheSourceProfile(t *testing.T) {
	img := image.NewRGBA(image.Rect(0, 0, 64, 48))
	for i := range img.Pix {
		img.Pix[i] = byte(i)
	}
	profile := testProfile("RGB ")
	var marked bytes.Buffer
	if err := jpeg.Encode(&marked, img, nil); err != nil {
		t.Fatal(err)
	}
	var heicData bytes.Buffer
	if err := heic.Encode(&heicData, img, heic.EncodeOptions{ICC: profile}); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		name, typ string
		data      []byte
	}{
		{"png", "image/png", pngWithProfile(t, img, profile)},
		{"jpeg", "image/jpeg", withICC(marked.Bytes(), profile)},
		{"heic", "image/heic", heicData.Bytes()},
	} {
		t.Run(tc.name, func(t *testing.T) {
			thumbnail, err := makeThumbnail(bytes.NewReader(tc.data), tc.typ)
			if err != nil {
				t.Fatal(err)
			}
			if got := embeddedProfile(t, thumbnail); !bytes.Equal(got, profile) {
				t.Fatalf("thumbnail profile: %d bytes, want the source's %d", len(got), len(profile))
			}
		})
	}
	rendering, err := render("photo", bytes.NewReader(heicData.Bytes()))
	if err != nil {
		t.Fatal(err)
	}
	if got := embeddedProfile(t, rendering); !bytes.Equal(got, profile) {
		t.Fatal("HEIC rendering lost its profile")
	}
	// No profile, or one that cannot describe an RGB JPEG, leaves the plain sRGB reading.
	for _, data := range [][]byte{pngWithProfile(t, img, testProfile("GRAY")), thumbnailPNG(t, 64, 48)} {
		thumbnail, err := makeThumbnail(bytes.NewReader(data), "image/png")
		if err != nil {
			t.Fatal(err)
		}
		if got := embeddedProfile(t, thumbnail); got != nil {
			t.Fatalf("unexpected profile of %d bytes", len(got))
		}
	}
}

func TestThumbnailSizeKeepsWidthForTallScreenshots(t *testing.T) {
	for _, tc := range []struct{ w, h, wantW, wantH int }{
		{1206, 2622, 601, 1307}, // iPhone screenshot: 512 px on the long edge left it 235 px wide
		{4288, 2848, 1088, 722},
		{300, 200, 300, 200},
		{20000, 1000, 2048, 102},
	} {
		if w, h := thumbnailSize(tc.w, tc.h); w != tc.wantW || h != tc.wantH {
			t.Errorf("%dx%d: got %dx%d, want %dx%d", tc.w, tc.h, w, h, tc.wantW, tc.wantH)
		}
	}
}

func TestBusyThumbnailStaysWithinTheClientLimit(t *testing.T) {
	img := image.NewRGBA(image.Rect(0, 0, 1024, 768))
	seed := uint32(1)
	for i := range img.Pix {
		seed = seed*1664525 + 1013904223
		img.Pix[i] = byte(seed >> 24)
	}
	var data bytes.Buffer
	if err := png.Encode(&data, img); err != nil {
		t.Fatal(err)
	}
	thumbnail, err := makeThumbnail(bytes.NewReader(data.Bytes()), "image/png")
	if err != nil || len(thumbnail) > thumbnailBytes {
		t.Fatalf("noise thumbnail: %d bytes, %v", len(thumbnail), err)
	}
}

func TestUpgradeDropsUnprofiledPreviewsOnce(t *testing.T) {
	dir := t.TempDir()
	s, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	m := thumbnailMessage(t, s, t.Context(), syntheticDevice(t, s), thumbnailPNG(t, 32, 16), "image/png")
	write := func() string {
		path := filepath.Join(s.blobsDir, m.ID+".thumbnail.jpg")
		if err := os.WriteFile(path, []byte("thumbnail"), 0o600); err != nil {
			t.Fatal(err)
		}
		return path
	}
	reopen := func() {
		s.Close()
		if s, err = OpenStore(t.Context(), dir); err != nil {
			t.Fatal(err)
		}
	}
	// A data directory last served by 1.0.8 has no record of the drop.
	if _, err := s.db.Exec("DELETE FROM maintenance WHERE task=?", profiledPreviewsTask); err != nil {
		t.Fatal(err)
	}
	path := write()
	reopen()
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("unprofiled thumbnail kept across the upgrade", err)
	}
	write()
	reopen()
	defer s.Close()
	var rows int
	if err := s.db.QueryRow("SELECT COUNT(*) FROM image_preview_cache WHERE message_id=?", m.ID).Scan(&rows); err != nil || rows != 1 {
		t.Fatalf("a thumbnail written after the upgrade was not adopted: %d rows, %v", rows, err)
	}
}
