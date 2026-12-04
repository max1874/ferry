package ferry

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"image"
	"image/color"
	"image/png"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func testPNG(t *testing.T, side int, shade uint8) []byte {
	t.Helper()
	img := image.NewGray(image.Rect(0, 0, side, side))
	for i := range img.Pix {
		img.Pix[i] = shade
	}
	img.Set(0, 0, color.Gray{255 - shade})
	var out bytes.Buffer
	if err := png.Encode(&out, img); err != nil {
		t.Fatal(err)
	}
	return out.Bytes()
}

func photoRequest(t *testing.T, h http.Handler, method, deviceID, token, mediaType string, body []byte) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(method, "http://127.0.0.1/api/v1/devices/"+deviceID+"/photo", bytes.NewReader(body))
	if mediaType != "" {
		request.Header.Set("Content-Type", mediaType)
	}
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	h.ServeHTTP(response, request)
	return response
}

func TestDeviceProfileLifecycleAndLegacyProjection(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := joinTestDevice(t, h, "Mac"), joinTestDevice(t, h, "Pixel")
	id, namePath := owner.Device.ID, "/api/v1/devices/"+owner.Device.ID+"/name"
	putName := func(token, body string, status int) {
		t.Helper()
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, namePath, body, token), status)
	}
	putName(peer.Token, `{"name":"Other"}`, http.StatusForbidden)
	for _, body := range []string{`{"name":" "}`, `{"name":"bad\u0007name"}`, `{"name":"valid","extra":1}`} {
		putName(owner.Token, body, http.StatusBadRequest)
	}
	putName(owner.Token, `{"name":"`+strings.Repeat("é", 33)+`"}`, http.StatusRequestEntityTooLarge)
	putName(owner.Token, `{"name":"  Ana  "}`, http.StatusOK)
	first := testPNG(t, 2, 40)
	assertStatus(t, photoRequest(t, h, "PUT", id, peer.Token, "image/png", first), http.StatusForbidden)
	r := photoRequest(t, h, "PUT", id, owner.Token, "image/png", first)
	assertStatus(t, r, http.StatusOK)
	var saved struct{ Photo string }
	decodeResponse(t, r, &saved)
	if len(saved.Photo) != 16 {
		t.Fatalf("photo revision = %q", saved.Photo)
	}
	r = photoRequest(t, h, "GET", id, peer.Token, "", nil)
	assertStatus(t, r, http.StatusOK)
	if !bytes.Equal(r.Body.Bytes(), first) || r.Header().Get("ETag") != "\""+saved.Photo+"\"" || r.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("photo = %v / %q", r.Header(), r.Body.String())
	}
	session := authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", owner.Token)
	if session.Header().Get("X-Ferry-Sender-Names") != "1" || session.Header().Get("X-Ferry-Sender-Photos") != "1" {
		t.Fatalf("capabilities = %v", session.Header())
	}
	sent := authenticatedRequest(t, h, http.MethodPost, "/api/v1/messages/text", `{"text":"hello"}`, owner.Token)
	assertStatus(t, sent, http.StatusCreated)
	assertProfile := func(w *httptest.ResponseRecorder) {
		t.Helper()
		var m Message
		decodeResponse(t, w, &m)
		if m.SenderID != id || m.SenderDisplayName != "Ana" || m.SenderPhoto != saved.Photo || !m.IsCurrentDevice {
			t.Fatalf("send response omitted current shared profile: %#v", m)
		}
	}
	assertProfile(sent)
	upload := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/messages/file",
		strings.NewReader("--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"note.txt\"\r\nContent-Type: text/plain\r\n\r\nhello\r\n--test--\r\n"))
	upload.Header.Set("Content-Type", "multipart/form-data; boundary=test")
	upload.Header.Set("Authorization", "Bearer "+owner.Token)
	uploaded := httptest.NewRecorder()
	h.ServeHTTP(uploaded, upload)
	assertStatus(t, uploaded, http.StatusCreated)
	assertProfile(uploaded)
	rows := func(path string) []Message {
		t.Helper()
		r := authenticatedRequest(t, h, http.MethodGet, path, "", peer.Token)
		assertStatus(t, r, http.StatusOK)
		var page struct{ Messages []Message }
		decodeResponse(t, r, &page)
		return page.Messages
	}
	modern := rows("/api/v1/messages?after_edit=0")
	if len(modern) != 2 || modern[0].SenderID != id || modern[0].SenderName != "Mac" || modern[0].SenderDisplayName != "Ana" || modern[0].SenderPhoto != saved.Photo {
		t.Fatalf("modern rows = %#v", modern)
	}
	legacy := rows("/api/v1/messages")
	if len(legacy) != 2 || legacy[0].SenderID != "" || legacy[0].SenderDisplayName != "" || legacy[0].SenderPhoto != "" {
		t.Fatalf("legacy rows = %#v", legacy)
	}
	list := authenticatedRequest(t, h, http.MethodGet, "/api/v1/devices", "", peer.Token)
	var devices struct{ Devices []ListedDevice }
	decodeResponse(t, list, &devices)
	found := false
	for _, d := range devices.Devices {
		if d.ID == id {
			found = d.Name == "Mac" && d.DisplayName == "Ana" && d.Photo == saved.Photo
		}
	}
	if !found {
		t.Fatalf("profile absent from devices = %s", list.Body)
	}
	putName(owner.Token, `{"name":"Ana Maria"}`, http.StatusOK)
	if rows("/api/v1/messages?after_edit=0")[0].SenderDisplayName != "Ana Maria" {
		t.Fatal("earlier row kept old profile")
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodDelete, namePath, "", peer.Token), http.StatusForbidden)
	assertStatus(t, authenticatedRequest(t, h, http.MethodDelete, namePath, "", owner.Token), http.StatusNoContent)
	assertStatus(t, photoRequest(t, h, "DELETE", id, peer.Token, "", nil), http.StatusForbidden)
	assertStatus(t, photoRequest(t, h, "DELETE", id, owner.Token, "", nil), http.StatusNoContent)
	if row := rows("/api/v1/messages?after_edit=0")[0]; row.SenderDisplayName != "" || row.SenderPhoto != "" || row.SenderName != "Mac" {
		t.Fatalf("removed profile = %#v", row)
	}
	putName(owner.Token, `{"name":"Ana"}`, http.StatusOK)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", first), http.StatusOK)
	assertStatus(t, authenticatedRequest(t, h, http.MethodDelete, "/api/v1/devices/"+id, "", peer.Token), http.StatusNoContent)
	var count int
	if err := store.db.QueryRow("SELECT (SELECT COUNT(*) FROM device_names)+(SELECT COUNT(*) FROM device_photos)").Scan(&count); err != nil || count != 0 {
		t.Fatalf("profiles after revoke = %d, %v", count, err)
	}
	assertStatus(t, photoRequest(t, h, "GET", id, peer.Token, "", nil), http.StatusNotFound)
	if err := store.setDeviceName(t.Context(), id, "stale"); err != ErrUnauthorized {
		t.Fatalf("stale write = %v", err)
	}
}

func TestDevicePhotoValidatesBytesAndDimensions(t *testing.T) {
	h, _ := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Owner")
	png := testPNG(t, 2, 10)
	webp, err := base64.StdEncoding.DecodeString("UklGRjwAAABXRUJQVlA4IDAAAADQAQCdASoBAAEAAUAmJaACdLoB+AADsAD+8ut//NgVzXPv9//S4P0uD9Lg/9KQAAA=")
	if err != nil {
		t.Fatal(err)
	}
	oversizedWebP := append([]byte(nil), webp...)
	binary.LittleEndian.PutUint16(oversizedWebP[26:28], 1025)
	for _, tc := range []struct {
		kind   string
		body   []byte
		status int
	}{
		{"image/png", png, 200},
		{"image/webp", webp, 200},
		{"image/jpeg", png, 415},
		{"image/png", png[:20], 415},
		{"image/svg+xml", []byte("<svg/>"), 415},
		{"image/png", testPNG(t, 1025, 0), 415},
		{"image/webp", webp[:len(webp)-1], 415},
		{"image/webp", oversizedWebP, 415},
		{"image/png", make([]byte, maxDevicePhotoBytes+1), 413},
	} {
		assertStatus(t, photoRequest(t, h, "PUT", owner.Device.ID, owner.Token, tc.kind, tc.body), tc.status)
	}
}
