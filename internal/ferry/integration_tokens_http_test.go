package ferry

import (
	"bytes"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

const integrationSettingsPath = "/api/v1/settings/integrations"

func TestIntegrationTokenManagementHTTP(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Mac")
	peer := joinTestDevice(t, h, "Mac") // ownership is not based on the name
	do := func(method, tail, body, deviceToken string, want int) *httptest.ResponseRecorder {
		t.Helper()
		r := authenticatedRequest(t, h, method, integrationSettingsPath+tail, body, deviceToken)
		if r.Code != want || r.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("%s %s: status %d (want %d), Cache-Control %q", method, tail, r.Code, want, r.Header().Get("Cache-Control"))
		}
		return r
	}
	assertEmpty := func(deviceToken string) {
		t.Helper()
		r := do(http.MethodGet, "", "", deviceToken, 200)
		var page struct{ Tokens []listedIntegration }
		decodeResponse(t, r, &page)
		assertJSONKeys(t, r.Body.Bytes(), "list", []string{"tokens"})
		if page.Tokens == nil || len(page.Tokens) != 0 {
			t.Fatal("expected an empty tokens array")
		}
	}
	assertEmpty(owner.Token)
	displayName := strings.Repeat("🚢", 64)
	r := do(http.MethodPost, "", `{"name":"  `+displayName+`　"}`, owner.Token, 201)
	keys := []string{"id", "name", "scope", "last4", "token"}
	assertJSONKeys(t, r.Body.Bytes(), "create", keys)
	var first issuedIntegration
	decodeResponse(t, r, &first)
	if !validID(first.ID) || first.Name != displayName || first.Scope != "read" || len(first.Last4) != 4 || !strings.HasSuffix(first.Token, first.Last4) {
		t.Fatal("create response metadata is incorrect")
	}
	tail := "/" + first.ID
	// Only the issuing device receives a new secret.
	do(http.MethodPost, tail+"/regenerate", "", peer.Token, 404)
	do(http.MethodPost, tail+"/regenerate", `{}`, owner.Token, 400)
	if dev, _, err := store.authenticateIntegration(t.Context(), first.Token); err != nil || dev != owner.Device {
		t.Fatal("unsuccessful management operation changed credential")
	}
	r = do(http.MethodPost, tail+"/regenerate", "", owner.Token, 200)
	assertJSONKeys(t, r.Body.Bytes(), "regenerate", keys)
	var second issuedIntegration
	decodeResponse(t, r, &second)
	if first.Token == second.Token || first.ID != second.ID || first.Name != second.Name || first.Scope != second.Scope ||
		len(second.Last4) != 4 || !strings.HasSuffix(second.Token, second.Last4) {
		t.Fatal("regenerate response metadata is incorrect")
	}
	assertIntegrationNotFound(t, store, first.Token)
	// Every device lists every token with the device that issued it; last use appears once it is used.
	listed := func(deviceToken string, keys ...string) listedIntegration {
		t.Helper()
		r := do(http.MethodGet, "", "", deviceToken, 200)
		var page struct{ Tokens []json.RawMessage }
		decodeResponse(t, r, &page)
		if len(page.Tokens) != 1 {
			t.Fatalf("list returned %d entries, want 1", len(page.Tokens))
		}
		assertJSONKeys(t, page.Tokens[0], "listed integration", keys)
		var entry listedIntegration
		if err := json.Unmarshal(page.Tokens[0], &entry); err != nil || entry.integrationMetadata != second.integrationMetadata ||
			entry.DeviceID != owner.Device.ID || entry.DeviceName != "Mac" {
			t.Fatal("list did not return the current metadata and issuing device")
		}
		return entry
	}
	listed(peer.Token, "id", "name", "scope", "last4", "device_id", "device_name")
	if r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", second.Token); r.Code != 200 {
		t.Fatalf("integration read: status %d", r.Code)
	}
	if used := listed(owner.Token, "id", "name", "scope", "last4", "device_id", "device_name", "last_used_at"); used.LastUsedAt == "" {
		t.Fatal("last use was not recorded")
	}
	// A regenerated secret has not been used yet.
	decodeResponse(t, do(http.MethodPost, tail+"/regenerate", "", owner.Token, 200), &second)
	listed(peer.Token, "id", "name", "scope", "last4", "device_id", "device_name")
	// Any device revokes any token.
	r = do(http.MethodDelete, tail, "", peer.Token, 204)
	if r.Body.Len() != 0 {
		t.Fatal("revocation did not return an empty response")
	}
	assertIntegrationNotFound(t, store, second.Token)
	assertEmpty(owner.Token)
	do(http.MethodDelete, tail, "", owner.Token, 404)
	do(http.MethodPost, tail+"/regenerate", "", owner.Token, 404)
	r = do(http.MethodPost, "", `{"scope":"read_write","name":"Uploads"}`, peer.Token, 201)
	var writer issuedIntegration
	decodeResponse(t, r, &writer)
	if got, scope, err := store.authenticateIntegration(t.Context(), writer.Token); err != nil || got != peer.Device || scope != "read_write" || writer.Scope != scope {
		t.Fatal("explicit scope was not retained")
	}
}

func TestIntegrationTokenNamesDoNotPersistOrEchoCredentials(t *testing.T) {
	store := openTestStore(t)
	var logs bytes.Buffer
	h := NewHandler(store, HandlerOptions{Logger: log.New(&logs, "", 0)})
	dev := joinTestDevice(t, h, "Mac")
	raw, _, err := newIntegrationToken()
	if err != nil {
		t.Fatal(err)
	}
	// The label guard matches the Web UI: reject the full shape anywhere,
	// even when the suffix isn't a canonical encoding of a live credential.
	for _, credential := range []string{raw, "ferry_int_" + strings.Repeat("_", 43)} {
		body := `{"name":"My ` + credential + ` copy"}`
		r := authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, body, dev.Token)
		if r.Code != 400 || strings.Contains(r.Body.String(), credential) || strings.Contains(logs.String(), credential) {
			t.Fatal("credential in label was accepted or echoed")
		}
	}
	entries, err := store.listIntegrations(t.Context())
	if err != nil || len(entries) != 0 {
		t.Fatal("credential-like label was persisted")
	}
}

func TestIntegrationTokenManagementStrictInput(t *testing.T) {
	h, store := newRawTestApp(t, false)
	dev := joinTestDevice(t, h, "Mac")
	for _, body := range []string{
		`{}`, `{"scope":"read"}`, `{"name":null}`, `{"name":" 　"}`,
		`{"name":"` + strings.Repeat("界", 65) + `"}`, `{"name":"Line\nBreak"}`, `{"name":"\tLabel"}`,
		`{"name":"\ud800"}`, `{"name":"` + string([]byte{0xff}) + `"}`,
		`{"name":"A","scope":null}`, `{"name":"A","scope":""}`, `{"name":"A","scope":"write"}`,
		`{"name":"A","scope":"read","sc\u006fpe":"read_write"}`, `{"name":"A","name":"B"}`,
		`{"name":"A","device_id":"other"}`, `{"name":"A"}{}`,
	} {
		r := authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, body, dev.Token)
		if r.Code != 400 || errorCode(t, r) != "invalid_request" {
			t.Fatalf("unexpected status %d for %q", r.Code, body)
		}
	}
	r := authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, `{"name":"`+strings.Repeat("A", maxJSONBody+1)+`"}`, dev.Token)
	if r.Code != 413 {
		t.Fatalf("oversize request: status %d", r.Code)
	}
	r = authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, "", dev.Token)
	if r.Code != 415 {
		t.Fatalf("missing Content-Type: status %d", r.Code)
	}
	entries, err := store.listIntegrations(t.Context())
	if err != nil || len(entries) != 0 {
		t.Fatal("invalid request created an integration")
	}
}
