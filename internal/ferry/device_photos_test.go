package ferry

import (
	"bytes"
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

func TestDevicePhotoLifecycle(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinEditDevice(t, h, "Mac")
	peer := joinEditDevice(t, h, "Pixel")
	third := joinEditDevice(t, h, "iPad")
	id := owner.Device.ID
	first := testPNG(t, 128, 40)

	// Type and size are checked from the bytes, never the declared type.
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/jpeg", first), 415)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/svg+xml", []byte(`<svg xmlns="http://www.w3.org/2000/svg"/>`)), 415)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", []byte("<html><script>alert(1)</script></html>")), 415)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", first[:40]), 415)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", testPNG(t, 1025, 0)), 415)
	webp := append([]byte("RIFF\x00\x00\x00\x00WEBPVP8 "), make([]byte, 20)...)
	binary.LittleEndian.PutUint32(webp[4:8], uint32(len(webp)-8))
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/webp", webp[:len(webp)-1]), 415)
	big := append(append([]byte{}, first...), make([]byte, maxDevicePhotoBytes)...)
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", big), 413)

	// Another device and an integration token cannot write it.
	assertStatus(t, photoRequest(t, h, "PUT", id, peer.Token, "image/png", first), 403)
	issued, err := store.createIntegration(t.Context(), id, "Bot", "read_write")
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, photoRequest(t, h, "PUT", id, issued.Token, "image/png", first), 403)
	assertStatus(t, photoRequest(t, h, "DELETE", id, issued.Token, "", nil), 403)
	assertStatus(t, photoRequest(t, h, "GET", id, owner.Token, "", nil), 404)

	r := photoRequest(t, h, "PUT", id, owner.Token, "image/png", first)
	assertStatus(t, r, 200)
	var set struct{ Photo string }
	decodeResponse(t, r, &set)
	if len(set.Photo) != 16 {
		t.Fatalf("revision %q", set.Photo)
	}
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/webp", webp), 200)
	r = photoRequest(t, h, "PUT", id, owner.Token, "image/png", first)
	decodeResponse(t, r, &set)

	for _, token := range []string{peer.Token, issued.Token} {
		r = photoRequest(t, h, "GET", id, token, "", nil)
		assertStatus(t, r, 200)
		if !bytes.Equal(r.Body.Bytes(), first) || r.Header().Get("Content-Type") != "image/png" ||
			r.Header().Get("X-Content-Type-Options") != "nosniff" || r.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("served photo headers %v", r.Header())
		}
	}

	// Message rows carry the sender and its current photo; the legacy projection does not.
	sent := authenticatedRequest(t, h, "POST", "/api/v1/messages/text", `{"text":"hello"}`, owner.Token)
	assertStatus(t, sent, 201)
	var created map[string]any
	decodeResponse(t, sent, &created)
	if created["sender_id"] != id || created["sender_photo"] != set.Photo {
		t.Fatalf("created row %v", created)
	}
	assertStatus(t, authenticatedRequest(t, h, "POST", "/api/v1/messages/text", `{"text":"plain"}`, peer.Token), 201)
	rows := func(path string) []map[string]any {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", path, "", third.Token)
		assertStatus(t, r, 200)
		var page struct{ Messages []map[string]any }
		decodeResponse(t, r, &page)
		return page.Messages
	}
	modern := rows("/api/v1/messages?live_only=1")
	if len(modern) != 2 || modern[0]["sender_id"] != id || modern[0]["sender_photo"] != set.Photo ||
		modern[1]["sender_id"] != peer.Device.ID || modern[1]["sender_photo"] != nil {
		t.Fatalf("modern rows %v", modern)
	}
	for _, row := range rows("/api/v1/messages") {
		if _, ok := row["sender_id"]; ok {
			t.Fatalf("legacy row gained sender fields: %v", row)
		}
		if _, ok := row["sender_photo"]; ok {
			t.Fatalf("legacy row gained sender fields: %v", row)
		}
	}
	listed := authenticatedRequest(t, h, "GET", "/api/v1/devices", "", third.Token)
	if !strings.Contains(listed.Body.String(), `"photo":"`+set.Photo+`"`) {
		t.Fatalf("devices list %s", listed.Body)
	}

	// Removing it reaches earlier rows at read time.
	assertStatus(t, photoRequest(t, h, "DELETE", id, peer.Token, "", nil), 403)
	assertStatus(t, photoRequest(t, h, "DELETE", id, owner.Token, "", nil), 204)
	assertStatus(t, photoRequest(t, h, "GET", id, owner.Token, "", nil), 404)
	if row := rows("/api/v1/messages?live_only=1")[0]; row["sender_photo"] != nil || row["sender_id"] != id {
		t.Fatalf("row after removal %v", row)
	}

	// Revoking the device deletes its photo with it.
	assertStatus(t, photoRequest(t, h, "PUT", id, owner.Token, "image/png", first), 200)
	assertStatus(t, authenticatedRequest(t, h, "DELETE", "/api/v1/devices/"+id, "", peer.Token), 204)
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM device_photos`).Scan(&count); err != nil || count != 0 {
		t.Fatalf("photos after revoke: %d, %v", count, err)
	}
	row := rows("/api/v1/messages?live_only=1")[0]
	if row["sender_photo"] != nil {
		t.Fatalf("revoked sender still has a photo: %v", row)
	}
	assertStatus(t, photoRequest(t, h, "GET", id, peer.Token, "", nil), 404)
}
