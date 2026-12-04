package ferry

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestLocalAIOrdinaryContentDoesNotAdmitWork(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Owner")
	initial := aiTestStatus(t, h, owner.Token)
	status := aiTestToggle(t, h, owner.Token, initial.Revision, true, 200)
	bridge := aiTestIssue(t, h, owner.Token, status.TimelineID, 201)
	var catalog struct {
		Timelines []timelineEntry `json:"timelines"`
	}
	decodeResponse(t, authenticatedRequest(t, h, http.MethodGet, catalogPath, "", owner.Token), &catalog)
	found := false
	for _, entry := range catalog.Timelines {
		if entry.ID == status.TimelineID {
			found = entry.Protected
		}
	}
	if !found {
		t.Fatal("enabled managed timeline was not listed with its protection")
	}
	root := catalogPath + "/" + status.TimelineID
	aiTestCall(t, h, owner.Token, "GET", root+"/messages", "", 200)
	aiTestCall(t, h, owner.Token, "POST", root+"/messages/text", `{"text":"ordinary shared note"}`, 201)
	q := fmt.Sprintf(`{"id":%q,"revision":%q,"kind":"prompt","text":"offline"}`, replyTestID(t), status.Revision)
	aiTestCall(t, h, owner.Token, "POST", root+"/interactions", q, 409)
	aiTestCall(t, h, owner.Token, "POST", "/api/v1/ai/claim", `{}`, 403)

	detail := catalogGetDetail(t, h, owner.Token, status.TimelineID, true)
	aiTestCall(t, h, owner.Token, "PATCH", root, fmt.Sprintf(`{"name":"ordinary","expected_name":%q}`, status.TimelineName), 409)
	aiTestCall(t, h, owner.Token, "DELETE", root, catalogPhrase("Delete timeline", detail.Revision), 409)
	aiTestCall(t, h, bridge.Token, "GET", "/api/v1/session", "", 403)
	var clients, jobs int
	if err := store.db.QueryRow(`SELECT (SELECT count(*) FROM ai_clients),(SELECT count(*) FROM ai_jobs)`).Scan(&clients, &jobs); err != nil || clients != 0 || jobs != 0 {
		t.Fatalf("setup admitted work: clients=%d jobs=%d err=%v", clients, jobs, err)
	}
}

func listedAITokens(t *testing.T, h http.Handler, token string) []listedIntegration {
	t.Helper()
	var result struct {
		Tokens []listedIntegration `json:"tokens"`
	}
	r := aiTestCall(t, h, token, "GET", integrationSettingsPath, "", 200)
	decodeResponse(t, r, &result)
	return result.Tokens
}

func TestLocalAITokensPreserveGlobalManagement(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := joinTestDevice(t, h, "Issuer"), joinTestDevice(t, h, "Peer")
	st := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	issued := aiTestIssue(t, h, owner.Token, st.TimelineID, 201)
	aiTestCall(t, h, owner.Token, "PUT", "/api/v1/devices/"+owner.Device.ID+"/name", `{"name":"Shared issuer"}`, 200)
	// Authentication records last use even though a bridge has no session access.
	aiTestCall(t, h, issued.Token, "GET", "/api/v1/session", "", 403)
	for _, token := range []string{owner.Token, peer.Token} {
		entries := listedAITokens(t, h, token)
		if len(entries) != 1 || entries[0].ID != issued.ID || entries[0].DeviceID != owner.Device.ID || entries[0].DeviceName != "Shared issuer" || entries[0].LastUsedAt == "" || entries[0].TimelineID != st.TimelineID {
			t.Fatalf("shared token metadata lost issuer, presence or binding: %+v", entries)
		}
		r := aiTestCall(t, h, token, "GET", integrationSettingsPath, "", 200)
		if strings.Contains(r.Body.String(), issued.Token) {
			t.Fatal("listing disclosed the secret")
		}
	}
	tail := integrationSettingsPath + "/" + issued.ID
	aiTestCall(t, h, peer.Token, "POST", tail+"/regenerate", "", 404)
	ctx := aiTestPrincipal(t, store, issued.Token)
	var rotated issuedIntegration
	decodeResponse(t, aiTestCall(t, h, owner.Token, "POST", tail+"/regenerate", "", 200), &rotated)
	if rotated.ID != issued.ID || rotated.Token == issued.Token || rotated.TimelineID != st.TimelineID {
		t.Fatal("regeneration changed the grant identity")
	}
	if entries := listedAITokens(t, h, peer.Token); len(entries) != 1 || entries[0].LastUsedAt != "" {
		t.Fatal("regeneration retained last use of the old secret")
	}
	aiTestGrant(t, store, ctx, ErrUnauthorized)
	aiTestCall(t, h, issued.Token, "GET", "/api/v1/session", "", 401)
	ctx = aiTestPrincipal(t, store, rotated.Token)
	current := aiTestStatus(t, h, peer.Token)
	off := aiTestToggle(t, h, peer.Token, current.Revision, false, 200)
	aiTestCall(t, h, owner.Token, "POST", tail+"/regenerate", "", 409)
	// PR #58 applies to the bridge as well: any joined device revokes it,
	// including while the managed binding is disabled.
	aiTestCall(t, h, peer.Token, "DELETE", tail, "", 204)
	aiTestGrant(t, store, ctx, ErrUnauthorized)
	if len(listedAITokens(t, h, owner.Token)) != 0 {
		t.Fatal("peer revocation left the bridge grant")
	}
	after := aiTestStatus(t, h, owner.Token)
	if after.Revision == off.Revision || after.Enabled {
		t.Fatal("revocation did not fence the disabled binding")
	}
	on := aiTestToggle(t, h, peer.Token, after.Revision, true, 200)
	replacement := aiTestIssue(t, h, peer.Token, on.TimelineID, 201)
	if replacement.TimelineID != issued.TimelineID {
		t.Fatal("reenabling changed the managed identity")
	}
	stale := aiTestPrincipal(t, store, replacement.Token)
	aiTestCall(t, h, owner.Token, "DELETE", "/api/v1/devices/"+peer.Device.ID, "", 204)
	aiTestGrant(t, store, stale, ErrUnauthorized)
	if len(listedAITokens(t, h, owner.Token)) != 0 {
		t.Fatal("issuer cascade left a bridge grant")
	}
}

func TestLocalAIConcurrentIssuersGetOneGrant(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := joinTestDevice(t, h, "Issuer"), joinTestDevice(t, h, "Peer")
	st := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	start := make(chan struct{})
	results := make(chan *httptest.ResponseRecorder, 2)
	for _, token := range []string{owner.Token, peer.Token} {
		go func(token string) {
			<-start
			results <- authenticatedRequest(t, h, "POST", integrationSettingsPath, fmt.Sprintf(`{"name":"Connector","scope":"ai_bridge","timeline_id":%q}`, st.TimelineID), token)
		}(token)
	}
	close(start)
	a, b := <-results, <-results
	if a.Code != 201 {
		a, b = b, a
	}
	if a.Code != 201 || b.Code != 409 || errorCode(t, b) != "ai_bridge_exists" {
		t.Fatalf("concurrent issuance: %d / %d", a.Code, b.Code)
	}
	entries := listedAITokens(t, h, peer.Token)
	if len(entries) != 1 {
		t.Fatal("concurrent devices issued multiple bridge grants")
	}
	var issued issuedIntegration
	decodeResponse(t, a, &issued)
	if entries[0].ID != issued.ID {
		t.Fatal("winner missing from the shared list")
	}
	for _, scope := range []string{"read", "read_write"} {
		generic, err := store.createIntegration(t.Context(), owner.Device.ID, "Generic", scope)
		if err != nil {
			t.Fatal(err)
		}
		aiTestCall(t, h, generic.Token, "GET", localAIPath, "", 403)
		aiTestIssue(t, h, generic.Token, st.TimelineID, 403)
		aiTestCall(t, h, generic.Token, "DELETE", integrationSettingsPath+"/"+issued.ID, "", 403)
	}
	// The bound timeline and credential class cannot be changed by SQL updates.
	for _, query := range []string{`UPDATE integration_tokens SET timeline_id=? WHERE id=?`, `UPDATE integration_tokens SET device_id=? WHERE id=?`} {
		if _, err := store.db.Exec(query, replyTestID(t), issued.ID); err == nil {
			t.Fatal("bridge grant was mutable")
		}
	}
	// A previously authenticated connector principal must not survive revocation.
	ctx := aiTestPrincipal(t, store, issued.Token)
	aiTestCall(t, h, owner.Token, "DELETE", integrationSettingsPath+"/"+issued.ID, "", 204)
	if aiTestGrant(t, store, ctx, ErrUnauthorized) != "" {
		t.Fatal("revoked grant had a generation")
	}
	if _, _, err := store.integrationLogin(t.Context(), issued.Token); !errors.Is(err, ErrNotFound) {
		t.Fatalf("revoked bridge still authenticated: %v", err)
	}
}
