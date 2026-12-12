package ferry

import (
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

const timeZonePath = "/api/v1/settings/time-zone"

func putTimeZone(t *testing.T, handler http.Handler, token, value, expected string) {
	t.Helper()
	response := authenticatedRequest(t, handler, http.MethodPut, timeZonePath,
		fmt.Sprintf(`{"time_zone":%q,"expected_time_zone":%q}`, value, expected), token)
	assertStatus(t, response, http.StatusOK)
	var got timeZoneSetting
	decodeResponse(t, response, &got)
	if got.TimeZone != value {
		t.Fatalf("saved zone = %q, want %q", got.TimeZone, value)
	}
}

func TestTimeZoneSessionCASAndStrictRequests(t *testing.T) {
	handler, _ := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Time settings")
	for _, path := range []string{timeZonePath, "/api/v1/session"} {
		response := authenticatedRequest(t, handler, http.MethodGet, path, "", owner.Token)
		assertStatus(t, response, http.StatusOK)
		if response.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("time zone must not be cached")
		}
		var got timeZoneSetting
		decodeResponse(t, response, &got)
		if got.TimeZone != "UTC" {
			t.Fatalf("default %q", got.TimeZone)
		}
	}
	putTimeZone(t, handler, owner.Token, "America/Sao_Paulo", "UTC")
	conflict := authenticatedRequest(t, handler, http.MethodPut, timeZonePath,
		`{"time_zone":"Asia/Tokyo","expected_time_zone":"UTC"}`, owner.Token)
	assertStatus(t, conflict, http.StatusConflict)
	if errorCode(t, conflict) != "time_zone_changed" {
		t.Fatal("wrong conflict code")
	}
	for _, body := range []string{
		`{}`, `[]`, `null`,
		`{"time_zone":"UTC"}`,
		`{"time_zone":null,"expected_time_zone":"UTC"}`,
		`{"time_zone":1,"expected_time_zone":"UTC"}`,
		`{"time_zone":"UTC","expected_time_zone":null}`,
		`{"time_zone":"UTC","expected_time_zone":"UTC","extra":true}`,
		`{"time_zone":"UTC","time_zone":"Asia/Tokyo","expected_time_zone":"UTC"}`,
		`{"time_zone":"UTC","expected_time_zone":"UTC"}{}`,
	} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, body, owner.Token), http.StatusBadRequest)
	}
	for _, invalid := range []string{"", "Local", "local", "UTC+03:00", "GMT", "PST", "America/Not_A_Zone", " America/Sao_Paulo", "../UTC"} {
		if validTimeZone(invalid) {
			t.Fatalf("accepted %q", invalid)
		}
		for _, body := range []string{
			fmt.Sprintf(`{"time_zone":%q,"expected_time_zone":"America/Sao_Paulo"}`, invalid),
			fmt.Sprintf(`{"time_zone":"UTC","expected_time_zone":%q}`, invalid),
		} {
			assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, body, owner.Token), http.StatusBadRequest)
		}
	}
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, "", owner.Token), http.StatusUnsupportedMediaType)
	assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, strings.Repeat(" ", 2049)+`{}`, owner.Token), http.StatusRequestEntityTooLarge)
	for _, path := range []string{timeZonePath, "/api/v1/session"} {
		var got timeZoneSetting
		decodeResponse(t, authenticatedRequest(t, handler, http.MethodGet, path, "", owner.Token), &got)
		if got.TimeZone != "America/Sao_Paulo" {
			t.Fatal("failed request changed the default")
		}
	}
}

func TestTimeZoneOnlyJoinedDevicesCanChangeIt(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Owner")
	body := `{"time_zone":"Asia/Tokyo","expected_time_zone":"UTC"}`
	for _, token := range []string{"", "invalid"} {
		assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, timeZonePath, "", token), http.StatusUnauthorized)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, body, token), http.StatusUnauthorized)
	}
	for _, scope := range []string{"read", "read_write"} {
		created := authenticatedRequest(t, handler, http.MethodPost, "/api/v1/settings/integrations",
			fmt.Sprintf(`{"name":"Time reader","scope":%q}`, scope), owner.Token)
		assertStatus(t, created, http.StatusCreated)
		var grant struct{ Token string }
		decodeResponse(t, created, &grant)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodGet, timeZonePath, "", grant.Token), http.StatusForbidden)
		assertStatus(t, authenticatedRequest(t, handler, http.MethodPut, timeZonePath, body, grant.Token), http.StatusForbidden)
	}
	revoked := joinTestDevice(t, handler, "Revoked")
	if err := store.DeleteDevice(t.Context(), owner.Device.ID, revoked.Device.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.setTimeZone(t.Context(), revoked.Device.ID, "Asia/Tokyo", "UTC"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked writer: %v", err)
	}
}

func TestTimeZoneConcurrentChangesHaveOneWinner(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, handler, "Owner")
	start := make(chan struct{})
	results := make(chan error, 2)
	var group sync.WaitGroup
	for _, zone := range []string{"Asia/Tokyo", "America/New_York"} {
		group.Go(func() {
			<-start
			_, err := store.setTimeZone(t.Context(), owner.Device.ID, zone, "UTC")
			results <- err
		})
	}
	close(start)
	group.Wait()
	close(results)
	winners, conflicts := 0, 0
	for err := range results {
		if err == nil {
			winners++
		} else if errors.Is(err, errTimeZoneChanged) {
			conflicts++
		} else {
			t.Fatal(err)
		}
	}
	if winners != 1 || conflicts != 1 {
		t.Fatalf("winners=%d conflicts=%d", winners, conflicts)
	}
}

func TestTimeZonePersistsWithoutChangingUTCInstants(t *testing.T) {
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
	putTimeZone(t, handler, owner.Token, "Pacific/Kiritimati", "UTC")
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
		t.Fatal("changing the zone rewrote stored instants")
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
	if value, err := reopened.timeZone(t.Context()); err != nil || value != "Pacific/Kiritimati" {
		t.Fatalf("persisted zone %q: %v", value, err)
	}
}

func TestTimeZoneUsesIANADaylightSavingRules(t *testing.T) {
	zone := "America/New_York"
	if !validTimeZone(zone) {
		t.Fatal("missing embedded IANA database")
	}
	location, err := time.LoadLocation(zone)
	if err != nil {
		t.Fatal(err)
	}
	before, _ := time.Parse(time.RFC3339, "2026-03-08T06:59:00Z")
	after := before.Add(time.Minute)
	if before.In(location).Format("15:04") != "01:59" || after.In(location).Format("15:04") != "03:00" {
		t.Fatal("zone does not retain daylight-saving rules")
	}
}
