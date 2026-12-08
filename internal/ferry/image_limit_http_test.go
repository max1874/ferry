package ferry

import (
	"bytes"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"mime"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/textproto"
	"strings"
	"testing"
)

const imageLimitHTTPPath = "/api/v1/settings/image-limit"

func putHTTPImageLimit(t *testing.T, handler http.Handler, token string, value, expected int64) {
	t.Helper()
	response := authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath,
		fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":%d}", value, expected), token)
	assertStatus(t, response, http.StatusOK)
	var got imageLimitSetting
	decodeResponse(t, response, &got)
	if got.MaxImageBytes != value {
		t.Fatalf("saved image limit = %d, want %d", got.MaxImageBytes, value)
	}
}

func uploadImagePolicyHTTP(t *testing.T, handler http.Handler, token, name, mediaType string, content []byte) *httptest.ResponseRecorder {
	t.Helper()
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	header := make(textproto.MIMEHeader)
	header.Set("Content-Disposition", mime.FormatMediaType("form-data", map[string]string{"name": "file", "filename": name}))
	header.Set("Content-Type", mediaType)
	part, err := writer.CreatePart(header)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := part.Write(content); err != nil {
		t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		t.Fatal(err)
	}
	// The server must classify the bytes it actually stores, including uploads
	// whose size was not supplied by the picker/provider.
	request := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", io.NopCloser(bytes.NewReader(body.Bytes())))
	request.ContentLength = -1
	request.Header.Set("Content-Type", writer.FormDataContentType())
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}

func TestHTTPImageLimitCapabilitiesCASAndValidation(t *testing.T) {
	handler, _ := newRawTestApp(t, false)
	joined := requestJSON(t, handler, http.MethodPost, "/api/v1/access/join", "{\"device_name\":\"Image owner\",\"password\":\"\"}")
	assertStatus(t, joined, http.StatusCreated)
	owner := decodeClaim(t, joined)
	if joined.Header().Get("X-Ferry-Image-Limit") != "1" {
		t.Fatal("join did not advertise the image policy")
	}
	session := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/session", "", owner.Token)
	assertStatus(t, session, http.StatusOK)
	if session.Header().Get("X-Ferry-Image-Limit") != "1" {
		t.Fatal("session did not advertise the image policy")
	}
	var initial imageLimitSetting
	decodeResponse(t, session, &initial)
	if initial.MaxImageBytes != DefaultMaxImageBytes {
		t.Fatalf("default image limit = %d", initial.MaxImageBytes)
	}
	putHTTPImageLimit(t, handler, owner.Token, MaxImageBytes, DefaultMaxImageBytes)
	conflict := authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath,
		fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":%d}", MinImageBytes, DefaultMaxImageBytes), owner.Token)
	assertStatus(t, conflict, http.StatusConflict)
	if errorCode(t, conflict) != "image_limit_changed" {
		t.Fatalf("wrong conflict: %s", conflict.Body)
	}
	for _, invalid := range []string{
		"{}",
		fmt.Sprintf("{\"max_image_bytes\":null,\"expected_max_image_bytes\":%d}", MaxImageBytes),
		fmt.Sprintf("{\"max_image_bytes\":0,\"expected_max_image_bytes\":%d}", MaxImageBytes),
		fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":%d}", MaxImageBytes+1, MaxImageBytes),
		fmt.Sprintf("{\"max_image_bytes\":1048576.5,\"expected_max_image_bytes\":%d}", MaxImageBytes),
		fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":null}", MinImageBytes),
		fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":%d,\"extra\":true}", MinImageBytes, MaxImageBytes),
	} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath, invalid, owner.Token), http.StatusBadRequest)
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath, "", owner.Token), http.StatusUnsupportedMediaType)
	putHTTPImageLimit(t, handler, owner.Token, MinImageBytes+1, MaxImageBytes)
	putHTTPImageLimit(t, handler, owner.Token, MinImageBytes, MinImageBytes+1)
	read := authenticatedRequest(t, handler, http.MethodGet, imageLimitHTTPPath, "", owner.Token)
	assertStatus(t, read, http.StatusOK)
	if read.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("shared image setting must not be cached")
	}
	var final imageLimitSetting
	decodeResponse(t, read, &final)
	if final.MaxImageBytes != MinImageBytes {
		t.Fatalf("persisted setting = %d", final.MaxImageBytes)
	}
	decodeResponse(t, authenticatedRequest(t, handler, http.MethodGet, "/api/v1/session", "", owner.Token), &final)
	if final.MaxImageBytes != MinImageBytes {
		t.Fatal("session did not report the updated shared setting")
	}
}

func TestHTTPImageLimitSettingsRequireJoinedDevice(t *testing.T) {
	handler, _ := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Owner")
	body := fmt.Sprintf("{\"max_image_bytes\":%d,\"expected_max_image_bytes\":%d}", MinImageBytes, DefaultMaxImageBytes)
	for _, token := range []string{"", "invalid-credential"} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, imageLimitHTTPPath, "", token), http.StatusUnauthorized)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath, body, token), http.StatusUnauthorized)
	}
	for _, scope := range []string{"read", "read_write"} {
		created := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/settings/integrations",
			fmt.Sprintf("{\"name\":\"Image policy client\",\"scope\":%q}", scope), owner.Token)
		assertStatus(t, created, http.StatusCreated)
		var grant struct{ Token string }
		decodeResponse(t, created, &grant)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, imageLimitHTTPPath, "", grant.Token), http.StatusForbidden)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, imageLimitHTTPPath, body, grant.Token), http.StatusForbidden)
	}
	putHTTPImageLimit(t, handler, owner.Token, MinImageBytes, DefaultMaxImageBytes)
}

func TestHTTPImageLimitMixedUploadsKeepBytesAndPerMessagePresentation(t *testing.T) {
	handler, _ := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Photo sender")
	putHTTPImageLimit(t, handler, owner.Token, MinImageBytes, DefaultMaxImageBytes)
	var tiny bytes.Buffer
	if err := png.Encode(&tiny, image.NewNRGBA(image.Rect(0, 0, 2, 2))); err != nil {
		t.Fatal(err)
	}
	atLimit := make([]byte, int(MinImageBytes))
	copy(atLimit, tiny.Bytes())
	largeA := append(bytes.Clone(atLimit), 0x41)
	largeB := append(bytes.Clone(atLimit), []byte("second large photo")...)
	type sample struct {
		name, mediaType, presentation string
		data                          []byte
	}
	samples := []sample{
		{"at-limit.png", "image/png", ImagePresentationImage, atLimit},
		{"large-a.png", "image/png", ImagePresentationFile, largeA},
		{"large-b.png", "image/png", ImagePresentationFile, largeB},
		{"ordinary.bin", "application/octet-stream", "", largeA},
	}
	var messages []Message
	converted := 0
	for _, item := range samples {
		ack := uploadImagePolicyHTTP(t, handler, owner.Token, item.name, item.mediaType, item.data)
		assertStatus(t, ack, http.StatusCreated)
		var message Message
		decodeResponse(t, ack, &message)
		if message.Kind != KindFile || message.File == nil || message.File.Presentation != item.presentation ||
			message.File.Name != item.name || message.File.MediaType != item.mediaType || message.File.Size != int64(len(item.data)) {
			t.Fatalf("upload changed content identity or presentation: %+v", message)
		}
		if strings.HasPrefix(message.File.MediaType, "image/") && message.File.Presentation == ImagePresentationFile {
			converted++
		}
		download := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+message.ID, "", owner.Token)
		assertStatus(t, download, http.StatusOK)
		if !bytes.Equal(download.Body.Bytes(), item.data) {
			t.Fatalf("original bytes changed for %s", item.name)
		}
		preview := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+message.ID+"/preview", "", owner.Token)
		if item.presentation == ImagePresentationImage {
			assertStatus(t, preview, http.StatusOK)
		} else {
			assertStatus(t, preview, http.StatusNotFound)
		}
		messages = append(messages, message)
	}
	if converted != 2 {
		t.Fatalf("mixed batch acknowledged %d converted photos, want exactly two", converted)
	}

	putHTTPImageLimit(t, handler, owner.Token, MaxImageBytes, MinImageBytes)
	newAck := uploadImagePolicyHTTP(t, handler, owner.Token, "admitted-after-increase.png", "image/png", largeA)
	assertStatus(t, newAck, http.StatusCreated)
	var admitted Message
	decodeResponse(t, newAck, &admitted)
	if admitted.File == nil || admitted.File.Presentation != ImagePresentationImage {
		t.Fatal("increasing the setting did not admit a newly uploaded photo")
	}
	putHTTPImageLimit(t, handler, owner.Token, MinImageBytes, MaxImageBytes)
	// Stored decisions survive later changes: admitted photos stay images and
	// photos already sent as files do not silently enter the gallery.
	history := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/messages?after=0&after_edit=0", "", owner.Token)
	assertStatus(t, history, http.StatusOK)
	var page struct{ Messages []Message }
	decodeResponse(t, history, &page)
	stored := make(map[string]Message)
	for _, message := range page.Messages {
		stored[message.ID] = message
	}
	for _, message := range append(messages, admitted) {
		got, found := stored[message.ID]
		if !found || got.File == nil || got.File.Presentation != message.File.Presentation {
			t.Fatalf("history reclassified %s after changing the setting", message.ID)
		}
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+messages[1].ID+"/preview", "", owner.Token), http.StatusNotFound)
	assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, "/api/v1/files/"+admitted.ID+"/preview", "", owner.Token), http.StatusOK)
}

func TestHTTPImageLimitDoesNotBypassMaximumFileSize(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Bounded uploader")
	if _, err := store.setMaxFileBytes(t.Context(), owner.Device.ID, 2, DefaultMaxFileBytes); err != nil {
		t.Fatal(err)
	}
	rejected := uploadImagePolicyHTTP(t, handler, owner.Token, "too-large.png", "image/png", []byte("123"))
	assertStatus(t, rejected, http.StatusRequestEntityTooLarge)
	if got := catalogGet(t, handler, owner.Token, defaultTimelineID).MessageCount; got != 0 {
		t.Fatalf("a rejected file was counted as a converted upload: %d messages", got)
	}
	setting := authenticatedRequest(t, handler, http.MethodGet, imageLimitHTTPPath, "", owner.Token)
	assertStatus(t, setting, http.StatusOK)
	var value map[string]json.RawMessage
	decodeResponse(t, setting, &value)
	if len(value) != 1 || value["max_image_bytes"] == nil {
		t.Fatal("image and general file limits were mixed into one setting")
	}
}
