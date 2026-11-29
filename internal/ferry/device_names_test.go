package ferry

import (
	"context"
	"crypto/sha256"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func nameRequest(t *testing.T, h http.Handler, method, deviceID, token, body string) *httptest.ResponseRecorder {
	t.Helper()
	request := httptest.NewRequest(method, "http://127.0.0.1/api/v1/devices/"+deviceID+"/name", strings.NewReader(body))
	if body != "" {
		request.Header.Set("Content-Type", "application/json")
	}
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	h.ServeHTTP(response, request)
	return response
}

func TestDeviceDisplayNameLifecycle(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinEditDevice(t, h, "Mac")
	peer := joinEditDevice(t, h, "Pixel")
	third := joinEditDevice(t, h, "iPad")
	id := owner.Device.ID

	session := authenticatedRequest(t, h, "GET", "/api/v1/session", "", owner.Token)
	if session.Header().Get("X-Ferry-Sender-Names") != "1" {
		t.Fatalf("session headers %v", session.Header())
	}

	// Validation: trimmed, required, bounded, no control characters, strict body.
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"   "}`), 400)
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"a\u0007b"}`), 400)
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"`+strings.Repeat("é", MaxSenderBytes/2+1)+`"}`), 413)
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":7}`), 400)
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"Ana","extra":1}`), 400)
	plain := httptest.NewRequest("PUT", "http://127.0.0.1/api/v1/devices/"+id+"/name", strings.NewReader(`{"name":"Ana"}`))
	plain.Header.Set("Authorization", "Bearer "+owner.Token)
	plainResponse := httptest.NewRecorder()
	h.ServeHTTP(plainResponse, plain)
	assertStatus(t, plainResponse, 415)

	// Another device and an integration token cannot write it.
	assertStatus(t, nameRequest(t, h, "PUT", id, peer.Token, `{"name":"Ana"}`), 403)
	issued, err := store.createIntegration(t.Context(), id, "Bot", "read_write")
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, nameRequest(t, h, "PUT", id, issued.Token, `{"name":"Ana"}`), 403)
	assertStatus(t, nameRequest(t, h, "DELETE", id, issued.Token, ""), 403)

	r := nameRequest(t, h, "PUT", id, owner.Token, `{"name":"  Ana  "}`)
	assertStatus(t, r, 200)
	var set struct {
		DisplayName string `json:"display_name"`
	}
	decodeResponse(t, r, &set)
	if set.DisplayName != "Ana" {
		t.Fatalf("set %q", set.DisplayName)
	}
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"Ana Maria"}`), 200)

	// Message rows carry the current name; the stored sender stays the device name.
	sent := authenticatedRequest(t, h, "POST", "/api/v1/messages/text", `{"text":"hello"}`, owner.Token)
	assertStatus(t, sent, 201)
	var created map[string]any
	decodeResponse(t, sent, &created)
	if created["sender_display_name"] != "Ana Maria" || created["sender_name"] != "Mac" {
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
	if len(modern) != 2 || modern[0]["sender_display_name"] != "Ana Maria" || modern[0]["sender_name"] != "Mac" ||
		modern[1]["sender_display_name"] != nil {
		t.Fatalf("modern rows %v", modern)
	}
	for _, row := range rows("/api/v1/messages") {
		if _, ok := row["sender_display_name"]; ok {
			t.Fatalf("legacy row gained the display name: %v", row)
		}
	}
	listed := authenticatedRequest(t, h, "GET", "/api/v1/devices", "", third.Token)
	if !strings.Contains(listed.Body.String(), `"display_name":"Ana Maria"`) || !strings.Contains(listed.Body.String(), `"name":"Mac"`) {
		t.Fatalf("devices list %s", listed.Body)
	}

	// Removing it reaches earlier rows at read time.
	assertStatus(t, nameRequest(t, h, "DELETE", id, peer.Token, ""), 403)
	assertStatus(t, nameRequest(t, h, "DELETE", id, owner.Token, ""), 204)
	assertStatus(t, nameRequest(t, h, "DELETE", id, owner.Token, ""), 204)
	if row := rows("/api/v1/messages?live_only=1")[0]; row["sender_display_name"] != nil || row["sender_name"] != "Mac" {
		t.Fatalf("row after removal %v", row)
	}
	if listed := authenticatedRequest(t, h, "GET", "/api/v1/devices", "", third.Token); strings.Contains(listed.Body.String(), "display_name") {
		t.Fatalf("devices list after removal %s", listed.Body)
	}

	// Revoking the device deletes its name with it.
	assertStatus(t, nameRequest(t, h, "PUT", id, owner.Token, `{"name":"Ana"}`), 200)
	assertStatus(t, authenticatedRequest(t, h, "DELETE", "/api/v1/devices/"+id, "", peer.Token), 204)
	var count int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM device_names`).Scan(&count); err != nil || count != 0 {
		t.Fatalf("names after revoke: %d, %v", count, err)
	}
	if row := rows("/api/v1/messages?live_only=1")[0]; row["sender_display_name"] != nil {
		t.Fatalf("revoked sender still has a name: %v", row)
	}
}

func TestStaleDeviceCleanupRemovesDisplayName(t *testing.T) {
	ctx := context.Background()
	store := openTestStore(t)
	now := time.Now().UTC()
	join := func(name string, lastSeen time.Duration) Device {
		t.Helper()
		device, err := store.CreateDevice(ctx, name, sha256.Sum256([]byte(name)))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`,
			now.Add(-lastSeen).Format(time.RFC3339Nano), device.ID); err != nil {
			t.Fatal(err)
		}
		return device
	}
	recent, gone := join("Recent", time.Hour), join("Gone", 200*24*time.Hour)
	for _, d := range []Device{recent, gone} {
		if err := store.setDeviceName(ctx, d.ID, d.Name+" person"); err != nil {
			t.Fatal(err)
		}
	}
	if removed, err := store.removeStaleDevices(ctx, now); err != nil || removed != 1 {
		t.Fatalf("removed %d, %v", removed, err)
	}
	if name, err := store.deviceName(ctx, gone.ID); err != nil || name != "" {
		t.Fatalf("stale device name %q, %v", name, err)
	}
	if name, err := store.deviceName(ctx, recent.ID); err != nil || name != "Recent person" {
		t.Fatalf("recent device name %q, %v", name, err)
	}
	if err := store.setDeviceName(ctx, gone.ID, "Back"); err != ErrUnauthorized {
		t.Fatalf("name for a removed device: %v", err)
	}
}
