package ferry

import (
	"bytes"
	"errors"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"testing"
)

func TestImageLimitStoreKeepsPerMessagePresentationAndOriginalBytes(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Image settings").Device
	if _, err := store.setMaxImageBytes(t.Context(), owner.ID, MinImageBytes, DefaultMaxImageBytes); err != nil {
		t.Fatal(err)
	}
	atLimit := bytes.Repeat([]byte{0x3c}, int(MinImageBytes))
	above := append(bytes.Clone(atLimit), 0x42)
	image, err := store.CreateFileForDevice(t.Context(), owner, "at.png", "image/png", bytes.NewReader(atLimit))
	if err != nil {
		t.Fatal(err)
	}
	file, err := store.CreateFileForDevice(t.Context(), owner, "above.png", "image/png", bytes.NewReader(above))
	if err != nil {
		t.Fatal(err)
	}
	ordinary, err := store.CreateFileForDevice(t.Context(), owner, "notes.bin", "application/octet-stream", strings.NewReader("notes"))
	if err != nil {
		t.Fatal(err)
	}
	if image.File.Presentation != ImagePresentationImage || file.File.Presentation != ImagePresentationFile || ordinary.File.Presentation != "" {
		t.Fatalf("presentations: %#v %#v %#v", image.File, file.File, ordinary.File)
	}
	// Simulate an existing row with no per-message policy. Settings never rewrites it.
	legacy, err := store.CreateFileForDevice(t.Context(), owner, "legacy.png", "image/png", strings.NewReader("legacy"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec("UPDATE messages SET file_presentation = NULL WHERE id = ?", legacy.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.setMaxImageBytes(t.Context(), owner.ID, MaxImageBytes, MinImageBytes); err != nil {
		t.Fatal(err)
	}
	for _, expected := range []struct {
		message Message
		body    []byte
		mode    string
	}{{image, atLimit, ImagePresentationImage}, {file, above, ImagePresentationFile}, {legacy, []byte("legacy"), ""}} {
		actual, input, err := store.OpenFile(t.Context(), expected.message.ID)
		if err != nil {
			t.Fatal(err)
		}
		data, err := io.ReadAll(input)
		input.Close()
		if err != nil || !bytes.Equal(data, expected.body) || actual.File.Presentation != expected.mode ||
			actual.File.Name != expected.message.File.Name || actual.File.MediaType != expected.message.File.MediaType {
			t.Fatalf("stored original or policy changed: %#v, %v", actual.File, err)
		}
	}
	if _, preview, err := store.OpenPreview(t.Context(), file.ID); !errors.Is(err, ErrNotFound) {
		if preview != nil {
			preview.Close()
		}
		t.Fatalf("file presentation gained a preview: %v", err)
	}
	dir := filepath.Dir(store.blobsDir)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	if value, err := reopened.maxImageBytes(t.Context()); err != nil || value != MaxImageBytes {
		t.Fatalf("persisted setting %d, %v", value, err)
	}
	got, input, err := reopened.OpenFile(t.Context(), file.ID)
	if err != nil {
		t.Fatal(err)
	}
	input.Close()
	if got.File.Presentation != ImagePresentationFile {
		t.Fatal("reopening reclassified an existing file")
	}
}

func TestImageLimitStoreClassifiesRealSizeAtPublication(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Uploader").Device
	started, release := make(chan struct{}), make(chan struct{})
	result := make(chan Message, 1)
	failure := make(chan error, 1)
	go func() {
		message, err := store.CreateFileForDevice(t.Context(), owner, "in-flight.png", "image/png",
			&gatedReader{started: started, release: release, data: bytes.Repeat([]byte{'x'}, int(MinImageBytes+1))})
		result <- message
		failure <- err
	}()
	<-started
	_, err := store.setMaxImageBytes(t.Context(), owner.ID, MinImageBytes, DefaultMaxImageBytes)
	close(release)
	if err != nil {
		t.Fatal(err)
	}
	message := <-result
	if err := <-failure; err != nil {
		t.Fatal(err)
	}
	if message.File.Size != MinImageBytes+1 || message.File.Presentation != ImagePresentationFile {
		t.Fatalf("publication did not use actual bytes/current setting: %#v", message.File)
	}
	// Ordinary file size limits still reject rather than claiming a converted success.
	if _, err := store.setMaxFileBytes(t.Context(), owner.ID, 2, DefaultMaxFileBytes); err != nil {
		t.Fatal(err)
	}
	if _, err := store.CreateFileForDevice(t.Context(), owner, "too-large.png", "image/png", strings.NewReader("123")); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("file limit bypassed: %v", err)
	}
}

func TestImageLimitStorePresentationValidationAndLegacyPolicy(t *testing.T) {
	for _, test := range []struct {
		mode, mime string
		size       int64
		valid      bool
	}{
		{"", "image/png", MaxImageBytes + 1, true},
		{ImagePresentationImage, "image/png", MaxImageBytes, true},
		{ImagePresentationImage, "image/png", MaxImageBytes + 1, false},
		{ImagePresentationFile, "image/png", MaxImageBytes + 1, true},
		{ImagePresentationImage, "text/plain", 1, false},
		{ImagePresentationFile, "text/plain", 1, false},
		{"unknown", "image/png", 1, false},
	} {
		if got := validFilePresentation(FileInfo{Presentation: test.mode, MediaType: test.mime, Size: test.size}); got != test.valid {
			t.Errorf("presentation %q %s %d: got %v", test.mode, test.mime, test.size, got)
		}
	}
}

func TestImageLimitStoreClassifiesAIArtifactsWithoutChangingTheirBytes(t *testing.T) {
	f, publication := artifactJob(t, "")
	if _, err := f.store.setMaxImageBytes(t.Context(), f.owner.Device.ID, MinImageBytes, DefaultMaxImageBytes); err != nil {
		t.Fatal(err)
	}
	large := strings.Repeat("x", int(MinImageBytes+1))
	body := artifactPrefix(t, publication) + artifactHeader("large.png", "image/png") + large +
		artifactHeader("small.png", "image/png") + "small" + artifactTestEnd
	artifactPost(f, body, http.StatusOK)
	messages := f.history()
	found := 0
	for _, message := range messages {
		if message.File == nil {
			continue
		}
		found++
		want, mode := "small", ImagePresentationImage
		if message.File.Name == "large.png" {
			want, mode = large, ImagePresentationFile
		}
		if message.File.Presentation != mode || message.File.MediaType != "image/png" {
			t.Fatalf("artifact classification %#v", message.File)
		}
		response := f.req("GET", f.root+"/files/"+message.ID, f.peer.Token, nil, http.StatusOK)
		if response.Body.String() != want {
			t.Fatal("artifact bytes changed")
		}
	}
	if found != 2 {
		t.Fatalf("artifacts=%d, want 2", found)
	}
}
