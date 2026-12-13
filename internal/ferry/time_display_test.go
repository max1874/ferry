package ferry

import (
	"net/http"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestTimeDisplayRemainsClientOnly(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Local display")
	response := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/session", "", owner.Token)
	assertStatus(t, response, http.StatusOK)
	var session map[string]any
	decodeResponse(t, response, &session)
	if _, exists := session["time_zone"]; exists {
		t.Fatal("Session must not choose a client display zone")
	}
	for _, method := range []string{http.MethodGet, http.MethodPut} {
		response := authenticatedRequest(t, handler, method, "/api/v1/settings/time-zone", `{"time_zone":"Asia/Tokyo"}`, owner.Token)
		assertStatus(t, response, http.StatusNotFound)
	}
	var settings int
	if err := store.db.QueryRow("SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = 'time_zone_settings'").Scan(&settings); err != nil {
		t.Fatal(err)
	}
	if settings != 0 {
		t.Fatal("a new store must not persist a display zone")
	}
}

func TestUTCInstantsSurviveRestartWithoutDisplaySettings(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "UTC writer")
	makeMessage := func() Message {
		response := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/messages/text", `{"text":"same instant","expires_in":600}`, owner.Token)
		assertStatus(t, response, http.StatusCreated)
		var message Message
		decodeResponse(t, response, &message)
		return message
	}
	before := makeMessage()
	after := makeMessage()
	edited, err := store.EditText(t.Context(), owner.Device.ID, after.ID, "edited instant", 0)
	if err != nil {
		t.Fatal(err)
	}
	file, err := store.CreateFileForDevice(t.Context(), owner.Device, "notes.txt", "text/plain", strings.NewReader("unchanged bytes"))
	if err != nil {
		t.Fatal(err)
	}
	var editedAt string
	if err := store.db.QueryRow("SELECT edited_at FROM message_text_history WHERE message_id = ? AND edit_sequence = ?", edited.ID, edited.EditSequence).Scan(&editedAt); err != nil {
		t.Fatal(err)
	}
	canonical := func(raw string) time.Time {
		t.Helper()
		value, err := time.Parse(time.RFC3339Nano, raw)
		if err != nil || value.UTC().Format(time.RFC3339Nano) != raw {
			t.Fatalf("non-UTC instant %q: %v", raw, err)
		}
		return value
	}
	for _, value := range []string{owner.Device.CreatedAt, before.CreatedAt, before.ExpiresAt, after.CreatedAt, after.ExpiresAt, editedAt, file.CreatedAt} {
		canonical(value)
	}
	if delta := canonical(after.ExpiresAt).Sub(canonical(after.CreatedAt)); delta < 600*time.Second || delta > 601*time.Second {
		t.Fatalf("expiry duration changed: %v", delta)
	}
	var persistedCreated, persistedExpiry string
	if err := store.db.QueryRow("SELECT created_at, expires_at FROM messages WHERE id = ?", before.ID).Scan(&persistedCreated, &persistedExpiry); err != nil {
		t.Fatal(err)
	}
	if persistedCreated != before.CreatedAt || persistedExpiry != before.ExpiresAt {
		t.Fatal("stored instants differ from the API")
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
	if err := reopened.db.QueryRow("SELECT created_at, expires_at FROM messages WHERE id = ?", before.ID).Scan(&persistedCreated, &persistedExpiry); err != nil {
		t.Fatal(err)
	}
	if persistedCreated != before.CreatedAt || persistedExpiry != before.ExpiresAt {
		t.Fatal("reopening the store changed UTC instants")
	}
}
