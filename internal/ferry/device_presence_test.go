package ferry

import (
	"context"
	"database/sql"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"testing"
	"time"
)

func TestDeviceListReportsLastSeenFromDeviceTokensOnly(t *testing.T) {
	dir := t.TempDir()
	store, err := OpenStore(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	clock := time.Now().Add(time.Hour).UTC()
	h := newHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, func() time.Time { return clock })
	owner := joinEditDevice(t, h, "Mac")
	phone := joinEditDevice(t, h, "Pixel")
	idle := joinEditDevice(t, h, "Old tablet")

	type listed struct {
		Devices []struct {
			ID         string  `json:"id"`
			CreatedAt  string  `json:"created_at"`
			LastSeenAt *string `json:"last_seen_at"`
		} `json:"devices"`
		ServerTime string `json:"server_time"`
	}
	list := func(handler http.Handler) (listed, map[string]*string) {
		t.Helper()
		r := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/devices", "", owner.Token)
		assertStatus(t, r, http.StatusOK)
		var page listed
		if err := json.Unmarshal(r.Body.Bytes(), &page); err != nil {
			t.Fatal(err)
		}
		seen := map[string]*string{}
		for _, d := range page.Devices {
			seen[d.ID] = d.LastSeenAt
		}
		return page, seen
	}
	stamp := func(at time.Time) string { return at.UTC().Format(time.RFC3339Nano) }
	stored := func(id string) sql.NullString {
		t.Helper()
		var value sql.NullString
		if err := store.db.QueryRowContext(t.Context(), `SELECT last_seen_at FROM devices WHERE id = ?`, id).Scan(&value); err != nil {
			t.Fatal(err)
		}
		return value
	}

	// Joining is the first contact; the server's clock comes with the list.
	page, seen := list(h)
	if page.ServerTime != stamp(clock) {
		t.Fatalf("server_time = %q, want %q", page.ServerTime, stamp(clock))
	}
	for _, d := range page.Devices {
		if d.ID == phone.Device.ID && (seen[d.ID] == nil || *seen[d.ID] != d.CreatedAt) {
			t.Fatalf("a just-joined device was last seen at %v, not its join %s", seen[d.ID], d.CreatedAt)
		}
	}

	// Its own requests move it forward. Within a minute only memory changes; the list shows the exact time.
	contact := clock
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", phone.Token), http.StatusOK)
	if got := stored(phone.Device.ID); got.String != stamp(contact) {
		t.Fatalf("first contact stored %q, want %q", got.String, stamp(contact))
	}
	clock = clock.Add(20 * time.Second)
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", phone.Token), http.StatusOK)
	if _, seen = list(h); *seen[phone.Device.ID] != stamp(clock) {
		t.Fatalf("listed last seen %q, want %q", *seen[phone.Device.ID], stamp(clock))
	}
	if got := stored(phone.Device.ID); got.String != stamp(contact) {
		t.Fatalf("a contact within a minute was written: %q", got.String)
	}
	clock = clock.Add(lastSeenWriteInterval)
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", phone.Token), http.StatusOK)
	persisted := clock
	if got := stored(phone.Device.ID); got.String != stamp(persisted) {
		t.Fatalf("after a minute stored %q, want %q", got.String, stamp(persisted))
	}

	// An integration token owned by the phone acts for it, but is not the phone.
	created := authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, `{"name":"Script"}`, phone.Token)
	assertStatus(t, created, http.StatusCreated)
	var integration issuedIntegration
	decodeResponse(t, created, &integration)
	clock = clock.Add(5 * time.Minute)
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", integration.Token), http.StatusOK)
	if _, seen = list(h); *seen[phone.Device.ID] != stamp(persisted) {
		t.Fatalf("an integration request moved the owner's last seen to %q", *seen[phone.Device.ID])
	}

	// A device not seen since this version started recording has no last_seen_at.
	if _, err := store.db.ExecContext(t.Context(), `UPDATE devices SET last_seen_at = NULL WHERE id = ?`, idle.Device.ID); err != nil {
		t.Fatal(err)
	}
	if _, seen = list(h); seen[idle.Device.ID] != nil {
		t.Fatalf("an unrecorded device listed last seen %q", *seen[idle.Device.ID])
	}

	// A restart keeps what was written, at most a minute behind.
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(context.Background(), dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { reopened.Close() })
	clock = clock.Add(time.Hour)
	restarted := newHandler(reopened, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, func() time.Time { return clock })
	if _, seen = list(restarted); *seen[phone.Device.ID] != stamp(persisted) || seen[idle.Device.ID] != nil {
		t.Fatalf("after a restart: phone %v, idle %v", seen[phone.Device.ID], seen[idle.Device.ID])
	}

	// Revoking a device forgets its in-memory contact.
	assertStatus(t, authenticatedRequest(t, restarted, http.MethodDelete, "/api/v1/devices/"+phone.Device.ID, "", owner.Token), http.StatusNoContent)
	reopened.presence.mu.Lock()
	_, kept := reopened.presence.seen[phone.Device.ID]
	reopened.presence.mu.Unlock()
	if kept {
		t.Fatal("a revoked device's contact stayed in memory")
	}
}

func TestLastSeenWriteFailureIsRetriedOnTheNextContact(t *testing.T) {
	store := openTestStore(t)
	h := newRawTestHandler(store)
	phone := joinEditDevice(t, h, "Pixel")
	at := time.Now().Add(time.Hour)
	if _, err := store.db.ExecContext(t.Context(), `CREATE TRIGGER refuse_seen BEFORE UPDATE OF last_seen_at ON devices BEGIN SELECT RAISE(ABORT, 'refused'); END`); err != nil {
		t.Fatal(err)
	}
	if err := store.markSeen(t.Context(), phone.Device.ID, at); err == nil {
		t.Fatal("a refused write was not reported")
	}
	if _, err := store.db.ExecContext(t.Context(), `DROP TRIGGER refuse_seen`); err != nil {
		t.Fatal(err)
	}
	// Within the interval, but the failed write did not count as persisted.
	if err := store.markSeen(t.Context(), phone.Device.ID, at.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	var value string
	if err := store.db.QueryRowContext(t.Context(), `SELECT last_seen_at FROM devices WHERE id = ?`, phone.Device.ID).Scan(&value); err != nil {
		t.Fatal(err)
	}
	if value != at.Add(time.Second).UTC().Format(time.RFC3339Nano) {
		t.Fatalf("retry stored %q", value)
	}
}

func newRawTestHandler(store *Store) http.Handler {
	return NewHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)})
}
