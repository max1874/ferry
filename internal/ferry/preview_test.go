package ferry

import (
	"bytes"
	"errors"
	"image"
	"image/jpeg"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/gen2brain/h265/heic"
)

func TestHEICPreviewIsRenderedOnceAndLeavesWithItsMessage(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	claim := decodeClaim(t, requestJSON(t, handler, http.MethodPost, "/api/v1/access/join", `{"device_name":"Chrome","password":""}`))
	var original bytes.Buffer
	if err := heic.Encode(&original, image.NewNRGBA(image.Rect(0, 0, 64, 32))); err != nil {
		t.Fatal(err)
	}
	photo, err := store.CreateFileForDevice(t.Context(), claim.Device, "IMG_0001.HEIC", "image/heic", bytes.NewReader(original.Bytes()))
	if err != nil {
		t.Fatal(err)
	}
	download := authenticatedRequest(t, handler, http.MethodGet, photo.File.DownloadURL, "", claim.Token)
	if !bytes.Equal(download.Body.Bytes(), original.Bytes()) {
		t.Fatal("download is not the original")
	}
	preview := authenticatedRequest(t, handler, http.MethodGet, photo.File.DownloadURL+"/preview", "", claim.Token)
	assertStatus(t, preview, http.StatusOK)
	if preview.Header().Get("Content-Type") != "image/jpeg" {
		t.Fatalf("preview type = %q", preview.Header().Get("Content-Type"))
	}
	if config, err := jpeg.DecodeConfig(preview.Body); err != nil || config.Width != 64 || config.Height != 32 {
		t.Fatalf("preview = %#v, %v", config, err)
	}
	rendering := filepath.Join(store.blobsDir, photo.ID+".preview.jpg")
	if _, err := os.Stat(rendering); err != nil {
		t.Fatalf("rendering was not kept: %v", err)
	}

	gif, err := store.CreateFileForDevice(t.Context(), claim.Device, "dot.gif", "image/gif", strings.NewReader("GIF89a"))
	if err != nil {
		t.Fatal(err)
	}
	if body := authenticatedRequest(t, handler, http.MethodGet, gif.File.DownloadURL+"/preview", "", claim.Token).Body.String(); body != "GIF89a" {
		t.Fatalf("other images preview as themselves, got %q", body)
	}
	page, err := store.CreateFileForDevice(t.Context(), claim.Device, "page.html", "text/html", strings.NewReader("<script>"))
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, page.File.DownloadURL+"/preview", "", claim.Token), http.StatusNotFound)

	assertStatus(t, authenticatedRequest(t, handler, http.MethodDelete, "/api/v1/messages/"+photo.ID, "", claim.Token), http.StatusOK)
	if _, err := os.Stat(rendering); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("recalled photo kept its rendering: %v", err)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, photo.File.DownloadURL+"/preview", "", claim.Token), http.StatusNotFound)
}

func TestStartupRemovesRenderingsWithoutTheirOriginal(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	live, err := store.CreateFile(t.Context(), "Mac", "IMG_0001.HEIC", "image/heic", strings.NewReader("original"))
	if err != nil {
		t.Fatal(err)
	}
	gone := strings.Repeat("a", 32)
	names := map[string]bool{
		live.ID + ".preview.jpg":  true,
		live.ID + ".preview.part": false,
		gone + ".preview.jpg":     false,
		gone + ".preview.part":    false,
	}
	for name := range names {
		if err := os.WriteFile(filepath.Join(store.blobsDir, name), []byte("rendering"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	store.Close()
	store, err = OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	for name, kept := range names {
		if _, err := os.Stat(filepath.Join(store.blobsDir, name)); (err == nil) != kept {
			t.Errorf("%s: kept = %v, want %v", name, err == nil, kept)
		}
	}
}
