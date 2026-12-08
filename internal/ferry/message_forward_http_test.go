package ferry

import (
	"bytes"
	"encoding/json"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func messageForwardJSON(t *testing.T, timeline, message string, edit int64) string {
	t.Helper()
	body, err := json.Marshal(map[string]any{
		"source_timeline_id":   timeline,
		"source_message_id":    message,
		"source_edit_sequence": edit,
	})
	if err != nil {
		t.Fatal(err)
	}
	return string(body)
}

func TestHTTPMessageForwardAttachmentsRemainAfterSourceRecall(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Original sender")
	forwarder := joinTestDevice(t, handler, "Forwarding device")
	target := catalogCreate(t, handler, owner.Token, "Copies")
	targetBase := catalogPath + "/" + target.ID
	photo := image.NewNRGBA(image.Rect(0, 0, 2, 2))
	photo.Set(0, 0, color.NRGBA{R: 90, G: 140, B: 200, A: 255})
	var photoBytes bytes.Buffer
	if err := png.Encode(&photoBytes, photo); err != nil {
		t.Fatal(err)
	}

	for _, item := range []struct {
		name, mediaType string
		bytes           []byte
	}{
		{"report.bin", "application/octet-stream", []byte("binary\x00attachment\r\n")},
		{"photo.png", "image/png", photoBytes.Bytes()},
	} {
		t.Run(item.name, func(t *testing.T) {
			original, err := store.CreateFileForDevice(t.Context(), owner.Device, item.name, item.mediaType, bytes.NewReader(item.bytes))
			if err != nil {
				t.Fatal(err)
			}
			response := authenticatedRequest(t, handler, http.MethodPost, targetBase+"/messages/forward",
				messageForwardJSON(t, defaultTimelineID, original.ID, 0), forwarder.Token)
			assertStatus(t, response, http.StatusCreated)
			var copied Message
			decodeResponse(t, response, &copied)
			if !validID(copied.ID) || copied.ID == original.ID || copied.Kind != KindFile || copied.File == nil {
				t.Fatalf("not an independent file message: %+v", copied)
			}
			if copied.File.Name != item.name || copied.File.MediaType != item.mediaType || copied.File.Size != int64(len(item.bytes)) {
				t.Fatalf("file metadata changed: %+v", copied.File)
			}
			if !strings.HasSuffix(copied.File.DownloadURL, "/"+copied.ID) || strings.Contains(copied.File.DownloadURL, original.ID) {
				t.Fatalf("copy download URL references the source: %q", copied.File.DownloadURL)
			}
			if copied.SenderID != forwarder.Device.ID || !copied.IsCurrentDevice {
				t.Fatalf("copy is not attributed to the forwarding device: %+v", copied)
			}
			originalBlob, err := os.Stat(filepath.Join(store.blobsDir, original.ID+".blob"))
			if err != nil {
				t.Fatal(err)
			}
			copiedBlob, err := os.Stat(filepath.Join(store.blobsDir, copied.ID+".blob"))
			if err != nil {
				t.Fatal(err)
			}
			if !os.SameFile(originalBlob, copiedBlob) {
				t.Fatal("the copy does not link to the original blob")
			}
			for _, phase := range []string{"before recall", "after recall"} {
				if phase == "after recall" {
					assertStatus(t, authenticatedRequest(t, handler, http.MethodDelete, "/api/v1/messages/"+original.ID, "", owner.Token), http.StatusOK)
					assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+original.ID, "", owner.Token), http.StatusNotFound)
				}
				download := authenticatedRequest(t, handler, http.MethodGet, targetBase+"/files/"+copied.ID, "", owner.Token)
				assertStatus(t, download, http.StatusOK)
				if !bytes.Equal(download.Body.Bytes(), item.bytes) {
					t.Fatalf("%s: copied bytes differ from the original", phase)
				}
			}
		})
	}
	if got := catalogGet(t, handler, owner.Token, target.ID).MessageCount; got != 2 {
		t.Fatalf("destination contains %d messages, want two copies", got)
	}
}

func TestHTTPMessageForwardTextVersionAndSourceScope(t *testing.T) {
	handler, _ := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Text owner")
	source := catalogCreate(t, handler, owner.Token, "Source")
	wrongScope := catalogCreate(t, handler, owner.Token, "Other source")
	sourceBase := catalogPath + "/" + source.ID
	created := authenticatedRequest(t, handler, http.MethodPost, sourceBase+"/messages/text", "{\"text\":\"First version\"}", owner.Token)
	assertStatus(t, created, http.StatusCreated)
	var original Message
	decodeResponse(t, created, &original)
	edited := authenticatedRequest(t, handler, http.MethodPut, sourceBase+"/messages/"+original.ID+"/text",
		"{\"text\":\"**Literal**\\nLine two: ç\",\"expected_edit_sequence\":0}", owner.Token)
	assertStatus(t, edited, http.StatusOK)
	var current Message
	decodeResponse(t, edited, &current)
	if current.EditSequence <= 0 || current.Text == nil {
		t.Fatalf("missing edited version: %+v", current)
	}
	for _, body := range []string{
		messageForwardJSON(t, source.ID, original.ID, 0),
		messageForwardJSON(t, wrongScope.ID, original.ID, current.EditSequence),
		messageForwardJSON(t, source.ID, strings.Repeat("f", 32), 0),
	} {
		rejected := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/messages/forward", body, owner.Token)
		assertStatus(t, rejected, http.StatusConflict)
		if errorCode(t, rejected) != "source_changed" {
			t.Fatalf("wrong source rejection: %s", rejected.Body)
		}
	}
	if got := catalogGet(t, handler, owner.Token, defaultTimelineID).MessageCount; got != 0 {
		t.Fatalf("rejected attempts created %d messages", got)
	}
	response := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/messages/forward",
		messageForwardJSON(t, source.ID, original.ID, current.EditSequence), owner.Token)
	assertStatus(t, response, http.StatusCreated)
	var copied Message
	decodeResponse(t, response, &copied)
	if copied.ID == original.ID || copied.Kind != KindText || copied.Text == nil || *copied.Text != *current.Text {
		t.Fatalf("literal text/version not copied: %+v", copied)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodDelete, sourceBase+"/messages/"+original.ID, "", owner.Token), http.StatusOK)
	recalled := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/messages/forward",
		messageForwardJSON(t, source.ID, original.ID, current.EditSequence), owner.Token)
	assertStatus(t, recalled, http.StatusConflict)
	if got := catalogGet(t, handler, owner.Token, defaultTimelineID).MessageCount; got != 1 {
		t.Fatalf("recall/retry changed the confirmed copy count: %d", got)
	}
}

func TestHTTPMessageForwardCapabilitiesPermissionsAndStrictBody(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	join := requestJSON(t, handler, http.MethodPost, "/api/v1/access/join", "{\"device_name\":\"Forward owner\",\"password\":\"\"}")
	assertStatus(t, join, http.StatusCreated)
	owner := decodeClaim(t, join)
	session := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/session", "", owner.Token)
	assertStatus(t, session, http.StatusOK)
	if join.Header().Get("X-Ferry-Message-Forward") != "1" || session.Header().Get("X-Ferry-Message-Forward") != "1" {
		t.Fatal("join/session did not advertise server-side forwarding")
	}
	target := catalogCreate(t, handler, owner.Token, "Destination")
	path := catalogPath + "/" + target.ID + "/messages/forward"
	original, err := store.CreateFileForDevice(t.Context(), owner.Device, "small.txt", "text/plain", strings.NewReader("data"))
	if err != nil {
		t.Fatal(err)
	}
	body := messageForwardJSON(t, defaultTimelineID, original.ID, 0)
	for _, token := range []string{"", "invalid-credential"} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, path, body, token), http.StatusUnauthorized)
	}
	type issued struct{ Token string }
	var reader, writer issued
	readIssued := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/settings/integrations", "{\"name\":\"Read-only backup\"}", owner.Token)
	assertStatus(t, readIssued, http.StatusCreated)
	decodeResponse(t, readIssued, &reader)
	writeIssued := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/settings/integrations", "{\"name\":\"Copy integration\",\"scope\":\"read_write\"}", owner.Token)
	assertStatus(t, writeIssued, http.StatusCreated)
	decodeResponse(t, writeIssued, &writer)
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, path, body, reader.Token), http.StatusForbidden)

	for _, invalid := range []string{
		"{}",
		"{\"source_timeline_id\":\"default\",\"source_message_id\":\"" + original.ID + "\"}",
		strings.Replace(body, "\"source_edit_sequence\":0", "\"source_edit_sequence\":-1", 1),
		strings.Replace(body, "\"source_edit_sequence\":0", "\"source_edit_sequence\":null", 1),
		strings.Replace(body, "\"source_edit_sequence\":0", "\"source_edit_sequence\":1.5", 1),
		strings.Replace(body, "\"source_edit_sequence\":0", "\"source_edit_sequence\":\"0\"", 1),
		strings.TrimSuffix(body, "}") + ",\"path\":\"../../outside\"}",
		strings.TrimSuffix(body, "}") + ",\"source_message_id\":\"" + original.ID + "\"}",
		body + "{}",
	} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, path, invalid, owner.Token), http.StatusBadRequest)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, path, "", owner.Token), http.StatusUnsupportedMediaType)
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, "/api/v1/messages/forward", body, owner.Token), http.StatusBadRequest)
	if got := catalogGet(t, handler, owner.Token, target.ID).MessageCount; got != 0 {
		t.Fatalf("invalid/unauthorized requests published %d messages", got)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPost, path, body, writer.Token), http.StatusCreated)
	if got := catalogGet(t, handler, owner.Token, target.ID).MessageCount; got != 1 {
		t.Fatalf("read-write integration did not create exactly one copy: %d", got)
	}
}

func TestHTTPMessageForwardRespectsCurrentFileLimit(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "File limit owner")
	target := catalogCreate(t, handler, owner.Token, "Copies")
	original, err := store.CreateFileForDevice(t.Context(), owner.Device, "original.bin", "application/octet-stream", strings.NewReader("four"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.setMaxFileBytes(t.Context(), owner.Device.ID, 2, DefaultMaxFileBytes); err != nil {
		t.Fatal(err)
	}
	rejected := authenticatedRequest(t, handler, http.MethodPost, catalogPath+"/"+target.ID+"/messages/forward",
		messageForwardJSON(t, defaultTimelineID, original.ID, 0), owner.Token)
	assertStatus(t, rejected, http.StatusRequestEntityTooLarge)
	if got := catalogGet(t, handler, owner.Token, target.ID).MessageCount; got != 0 {
		t.Fatalf("oversized attachment created %d destination messages", got)
	}
	originalDownload := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+original.ID, "", owner.Token)
	assertStatus(t, originalDownload, http.StatusOK)
	if originalDownload.Body.String() != "four" {
		t.Fatal("failed copy altered the original")
	}
}

func TestHTTPMessageForwardRejectsProtectedDestinationWithoutOrphan(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Copy owner")
	settings := aiTestStatus(t, handler, owner.Token)
	enabled := aiTestToggle(t, handler, owner.Token, settings.Revision, true, http.StatusOK)
	original, err := store.CreateFileForDevice(t.Context(), owner.Device, "source.txt", "text/plain", strings.NewReader("source"))
	if err != nil {
		t.Fatal(err)
	}
	before, err := os.ReadDir(store.blobsDir)
	if err != nil {
		t.Fatal(err)
	}
	rejected := authenticatedRequest(t, handler, http.MethodPost,
		catalogPath+"/"+enabled.TimelineID+"/messages/forward",
		messageForwardJSON(t, defaultTimelineID, original.ID, 0), owner.Token)
	assertStatus(t, rejected, http.StatusConflict)
	if errorCode(t, rejected) != "forward_destination_unavailable" {
		t.Fatalf("wrong protected destination error: %s", rejected.Body)
	}
	if got := catalogGetDetail(t, handler, owner.Token, enabled.TimelineID, true).MessageCount; got != 0 {
		t.Fatalf("direct copy created %d messages in the protected timeline", got)
	}
	after, err := os.ReadDir(store.blobsDir)
	if err != nil {
		t.Fatal(err)
	}
	if len(after) != len(before) {
		t.Fatalf("rejected copy left orphan blobs: before=%d, after=%d", len(before), len(after))
	}
	for i := range before {
		if before[i].Name() != after[i].Name() {
			t.Fatal("rejected copy changed the stored blobs")
		}
	}
}
