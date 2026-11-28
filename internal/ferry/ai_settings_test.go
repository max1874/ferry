package ferry

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"testing"
)

const localAIPath = "/api/v1/settings/local-ai"

func aiTestCall(t *testing.T, h http.Handler, token, method, path, body string, want int) *httptest.ResponseRecorder {
	t.Helper()
	r := authenticatedRequest(t, h, method, path, body, token)
	if r.Code != want || r.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("%s %s: got %d (Cache-Control %q), want %d no-store", method, path, r.Code, r.Header().Get("Cache-Control"), want)
	}
	return r
}
func aiTestStatus(t *testing.T, h http.Handler, token string) localAIStatus {
	t.Helper()
	var st localAIStatus
	decodeResponse(t, aiTestCall(t, h, token, "GET", localAIPath, "", 200), &st)
	return st
}
func aiTestToggle(t *testing.T, h http.Handler, token, from string, to bool, want int) localAIStatus {
	t.Helper()
	var st localAIStatus
	w := aiTestCall(t, h, token, "PUT", localAIPath, fmt.Sprintf(`{"enabled":%t,"revision":%q}`, to, from), want)
	if want == 200 {
		decodeResponse(t, w, &st)
	}
	return st
}
func aiTestIssue(t *testing.T, h http.Handler, token, timeline string, want int) issuedIntegration {
	t.Helper()
	w := aiTestCall(t, h, token, "POST", integrationSettingsPath, fmt.Sprintf(`{"scope":"ai_bridge","name":"Local Pi","timeline_id":%q}`, timeline), want)
	var issued issuedIntegration
	if want == 201 {
		decodeResponse(t, w, &issued)
	}
	return issued
}

const legacyAIPolicyEnv = "FERRY_AI_OPERATOR_DEVICE_IDS"

func newDefaultAITestApp(t *testing.T) (http.Handler, *Store) {
	t.Helper()
	// Exercise an unconfigured installation even on an explicitly restricted host.
	if _, set := os.LookupEnv(legacyAIPolicyEnv); set {
		t.Setenv(legacyAIPolicyEnv, "") // save the inherited value for test cleanup
		if err := os.Unsetenv(legacyAIPolicyEnv); err != nil {
			t.Fatal(err)
		}
	}
	return newRawTestApp(t, false)
}

func TestParseAIOperators(t *testing.T) {
	a, b := strings.Repeat("a", 32), strings.Repeat("b", 32)
	for _, blank := range []string{"", " \t "} {
		if policy := parseAIOperators(blank); !policy.allows(a) || !policy.allows(b) || policy.allows("") {
			t.Fatal("blank setting should use the joined-device policy")
		}
	}
	for _, value := range []string{"*", "first", strings.ToUpper(a), ",", a + ",unknown", a + ","} {
		if policy := parseAIOperators(value); policy.allows(a) || policy.allows(b) {
			t.Fatalf("accepted malformed operator config %q", value)
		}
	}
	if policy := parseAIOperators(" " + a + ", " + b + "," + a); !policy.allows(a) || !policy.allows(b) || policy.allows(strings.Repeat("c", 32)) {
		t.Fatal("valid allowlist not recognized")
	}
}

func TestLocalAIStartupPolicy(t *testing.T) {
	dir := t.TempDir()
	t.Setenv(legacyAIPolicyEnv, "") // existing Compose default
	s := openIntegrationStore(t, dir)
	h := NewHandler(s, HandlerOptions{})
	first := catalogJoin(t, h)
	peer := catalogJoin(t, h)
	st := aiTestStatus(t, h, first.Token)
	if !st.CanOperate || st.Enabled || st.Online || st.TimelineID != "" || st.TimelineName != "" || !validID(st.Revision) || st.Commands == nil {
		t.Fatalf("default status = %+v", st)
	}
	on := aiTestToggle(t, h, first.Token, st.Revision, true, 200)
	bridge := aiTestIssue(t, h, first.Token, on.TimelineID, 201)
	t.Setenv(legacyAIPolicyEnv, peer.Device.ID)
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = openIntegrationStore(t, dir)
	h = NewHandler(s, HandlerOptions{})
	allowed := aiTestStatus(t, h, peer.Token)
	if !allowed.CanOperate || !allowed.Enabled || allowed.TimelineID != on.TimelineID || aiTestStatus(t, h, first.Token).CanOperate {
		t.Fatal("restart did not load operator policy")
	}
	aiTestToggle(t, h, first.Token, allowed.Revision, false, 403)
	aiTestIssue(t, h, first.Token, on.TimelineID, 403)
	tail := integrationSettingsPath + "/" + bridge.ID
	aiTestCall(t, h, first.Token, "POST", tail+"/regenerate", "", 403)
	aiTestCall(t, h, first.Token, "DELETE", tail, "", 403)
	aiTestCall(t, h, bridge.Token, "POST", "/api/v1/ai/claim", fmt.Sprintf(`{"client_id":%q,"busy":false}`, oldFileID), 403)
	invoke := fmt.Sprintf(`{"id":%q,"revision":%q,"kind":"prompt","text":"test"}`, oldMessageID, allowed.Revision)
	aiTestCall(t, h, first.Token, "POST", catalogPath+"/"+on.TimelineID+"/interactions", invoke, 403)
	r := aiTestCall(t, h, peer.Token, "GET", "/api/v1/session", "", 200)
	if r.Header().Get("X-Ferry-Local-AI") != "1" {
		t.Fatal("missing capability")
	}
	for _, b := range []string{`{}`, `{"enabled":true,"revision":null}`, fmt.Sprintf(`{"enabled":null,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":true,"Enabled":true,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":false,"enabled":true,"revision":%q}`, st.Revision)} {
		aiTestCall(t, h, peer.Token, "PUT", localAIPath, b, 400)
	}
	off := aiTestToggle(t, h, peer.Token, allowed.Revision, false, 200)
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	t.Setenv(legacyAIPolicyEnv, peer.Device.ID+",bad")
	h = NewHandler(openIntegrationStore(t, dir), HandlerOptions{})
	denied := aiTestStatus(t, h, peer.Token)
	if denied.CanOperate || denied.Enabled || denied.TimelineID != off.TimelineID {
		t.Fatal("malformed nonempty policy must deny even its valid entries")
	}
	aiTestToggle(t, h, peer.Token, denied.Revision, true, 403)
}

func TestLocalAIToggleAndCatalogFence(t *testing.T) {
	h, s := newDefaultAITestApp(t)
	owner := catalogJoin(t, h)
	peer := catalogJoin(t, h)
	catalogCreate(t, h, owner.Token, "aGeNt")
	catalogCreate(t, h, owner.Token, "aGent (2)")
	st := aiTestStatus(t, h, owner.Token)
	// Race two acknowledgements for the same requested transition. They must
	// return the same managed identity and generation, not adopt either name.
	start := make(chan struct{})
	replies := make(chan *httptest.ResponseRecorder, 2)
	for _, device := range []claimResponse{owner, peer} {
		go func() {
			<-start
			replies <- authenticatedRequest(t, h, "PUT", localAIPath, fmt.Sprintf(`{"enabled":true,"revision":%q}`, st.Revision), device.Token)
		}()
	}
	close(start)
	var a, b localAIStatus
	for _, dest := range []*localAIStatus{&a, &b} {
		r := <-replies
		assertStatus(t, r, 200)
		decodeResponse(t, r, dest)
	}
	if !a.Enabled || !a.CanOperate || a.Online || !validID(a.TimelineID) || a.TimelineID != b.TimelineID || a.TimelineName != "Agent (3)" || a.Revision != b.Revision || a.Revision == st.Revision {
		t.Fatalf("race returned %+v and %+v", a, b)
	}
	var names []string
	for _, cmd := range a.Commands {
		if cmd.Description == "" {
			t.Fatal("empty description")
		}
		names = append(names, cmd.Command)
	}
	if !slices.Equal(names, []string{"help", "status", "queue", "abort", "stop"}) {
		t.Fatal("unexpected command names", names)
	}
	msg, err := s.CreateText(withTimeline(t.Context(), a.TimelineID), "Mac", "https://example.org/note")
	if err != nil {
		t.Fatal(err)
	}
	if err := s.checkPreviewLink(withTimeline(t.Context(), a.TimelineID), peer.Device.ID, msg.ID, *msg.Text); !errors.Is(err, ErrNotFound) {
		t.Fatalf("managed preview %v", err)
	}
	aiTestToggle(t, h, owner.Token, st.Revision, false, 409)
	off := aiTestToggle(t, h, owner.Token, a.Revision, false, 200)
	if off.Enabled || off.TimelineID != a.TimelineID || off.Revision == a.Revision || catalogGetDetail(t, h, peer.Token, a.TimelineID, true).MessageCount != 1 {
		t.Fatalf("disable lost identity/history: %+v", off)
	}
	if err := s.checkPreviewLink(withTimeline(t.Context(), off.TimelineID), peer.Device.ID, msg.ID, *msg.Text); !errors.Is(err, ErrNotFound) {
		t.Fatal("disabled managed timeline allowed preview")
	}
	back := aiTestToggle(t, h, owner.Token, off.Revision, true, 200)
	if back.TimelineID != a.TimelineID || back.Revision == off.Revision {
		t.Fatal("reenable broke identity or fencing")
	}
	base := catalogPath + "/" + a.TimelineID
	for range 2 { // populated and then empty: both clears fence AI work
		before := aiTestStatus(t, h, owner.Token)
		detail := catalogGetDetail(t, h, peer.Token, a.TimelineID, true)
		aiTestCall(t, h, peer.Token, "POST", base+"/clear", catalogPhrase("Delete all", detail.Revision), 200)
		after := aiTestStatus(t, h, owner.Token)
		if !after.Enabled || after.TimelineID != a.TimelineID || before.Revision == after.Revision {
			t.Fatal("clear did not advance AI binding")
		}
		if cleared := catalogGetDetail(t, h, peer.Token, a.TimelineID, true); cleared.MessageCount != 0 || cleared.Revision == detail.Revision {
			t.Fatalf("clear did not consume the catalog revision: %+v", cleared)
		}
		aiTestToggle(t, h, owner.Token, before.Revision, true, 409)
	}
}

// Capture the middleware's authenticated principal before a concurrent change;
// the subsequent write transaction cannot rely on that snapshot alone.
func aiTestPrincipal(t *testing.T, s *Store, token string) context.Context {
	t.Helper()
	owner, credential, err := s.integrationLogin(t.Context(), token)
	if err != nil {
		t.Fatal("could not authenticate fixture")
	}
	ctx := context.WithValue(t.Context(), deviceContextKey{}, owner)
	return context.WithValue(ctx, integrationContextKey{}, credential)
}
func aiTestGrant(t *testing.T, s *Store, ctx context.Context, want error) string {
	t.Helper()
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	_, gen, err := s.aiConnectorGrant(ctx, tx)
	if !errors.Is(err, want) {
		t.Fatalf("grant returned %v, want %v", err, want)
	}
	return gen
}

func TestLocalAIConnectorBoundariesAndCredentialFences(t *testing.T) {
	h, s := newDefaultAITestApp(t)
	owner, other := catalogJoin(t, h), catalogJoin(t, h)
	st := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	path := catalogPath + "/" + st.TimelineID + "/interactions"
	invoke := fmt.Sprintf(`{"id":"%s","revision":%q,"kind":"prompt","text":"test"}`, oldMessageID, st.Revision)
	aiTestCall(t, h, owner.Token, "POST", catalogPath+"/default/interactions", invoke, 404)
	for _, body := range []string{`{"name":"Pi","scope":"ai_bridge"}`, `{"name":"Pi","scope":"ai_bridge","timeline_id":"default"}`, `{"name":"Pi","scope":"read","timeline_id":""}`} {
		aiTestCall(t, h, owner.Token, "POST", integrationSettingsPath, body, 400)
	}
	aiTestIssue(t, h, owner.Token, oldMessageID, 404)
	bridge := aiTestIssue(t, h, owner.Token, st.TimelineID, 201)
	if bridge.TimelineID != st.TimelineID {
		t.Fatal("missing immutable grant association")
	}
	aiTestIssue(t, h, other.Token, st.TimelineID, 409)
	const claim = "/api/v1/ai/claim"
	poll := fmt.Sprintf(`{"client_id":%q,"busy":false}`, oldFileID)
	aiTestToggle(t, h, "", st.Revision, false, 401)
	aiTestIssue(t, h, "", st.TimelineID, 401)
	aiTestCall(t, h, "", "POST", claim, poll, 401)
	for _, scope := range []string{"read", "read_write"} {
		var generic issuedIntegration
		decodeResponse(t, aiTestCall(t, h, owner.Token, "POST", integrationSettingsPath, fmt.Sprintf(`{"scope":%q,"name":"generic"}`, scope), 201), &generic)
		for _, ep := range []string{claim, "/api/v1/ai/result", "/api/v1/ai/menu", path} {
			aiTestCall(t, h, generic.Token, "POST", ep, `{}`, 403)
		}
		aiTestCall(t, h, generic.Token, "GET", localAIPath, "", 403)
		aiTestToggle(t, h, generic.Token, st.Revision, false, 403)
		aiTestIssue(t, h, generic.Token, st.TimelineID, 403)
		aiTestCall(t, h, generic.Token, "GET", catalogPath+"/"+st.TimelineID+"/messages", "", 200)
	}
	for _, ep := range []string{claim, "/api/v1/ai/result", "/api/v1/ai/menu"} {
		aiTestCall(t, h, owner.Token, "POST", ep, `{}`, 403)
	}
	for _, op := range []struct{ method, path string }{{"GET", catalogPath}, {"GET", localAIPath}, {"GET", "/api/v1/session"}, {"GET", catalogPath + "/" + st.TimelineID + "/messages"}, {"POST", "/api/v1/messages/text"}, {"POST", path}, {"POST", integrationSettingsPath}} {
		aiTestCall(t, h, bridge.Token, op.method, op.path, "", 403)
	}
	aiTestCall(t, h, bridge.Token, "POST", claim, poll, 200)
	if !aiTestStatus(t, h, other.Token).Online {
		t.Fatal("live bridge not reported online")
	}
	ctx := aiTestPrincipal(t, s, bridge.Token)
	if gen := aiTestGrant(t, s, ctx, nil); gen != st.Revision {
		t.Fatal("unexpected initial grant generation")
	}
	tail := integrationSettingsPath + "/" + bridge.ID
	aiTestCall(t, h, other.Token, "POST", tail+"/regenerate", "", 404)
	aiTestCall(t, h, other.Token, "DELETE", tail, "", 404)
	var rotated issuedIntegration
	decodeResponse(t, aiTestCall(t, h, owner.Token, "POST", tail+"/regenerate", "", 200), &rotated)
	aiTestGrant(t, s, ctx, ErrUnauthorized)
	aiTestCall(t, h, bridge.Token, "POST", claim, poll, 401)
	changed := aiTestStatus(t, h, owner.Token)
	if changed.Online || changed.Revision == st.Revision || rotated.TimelineID != st.TimelineID {
		t.Fatal("rotation did not fence the active session")
	}
	ctx = aiTestPrincipal(t, s, rotated.Token)
	if aiTestGrant(t, s, ctx, nil) != changed.Revision {
		t.Fatal("rotated credential not usable")
	}
	// A peer can toggle shared AI but cannot replace the issuer's token by doing so.
	off := aiTestToggle(t, h, other.Token, changed.Revision, false, 200)
	aiTestGrant(t, s, ctx, errAIDisabled)
	aiTestCall(t, h, owner.Token, "POST", tail+"/regenerate", "", 409)
	aiTestToggle(t, h, other.Token, off.Revision, true, 200)
	aiTestIssue(t, h, other.Token, st.TimelineID, 409)
	before := aiTestStatus(t, h, owner.Token)
	aiTestCall(t, h, owner.Token, "DELETE", tail, "", 204)
	aiTestGrant(t, s, ctx, ErrUnauthorized)
	after := aiTestStatus(t, h, owner.Token)
	if before.Revision == after.Revision {
		t.Fatal("revoke left old generation")
	}
	replacement := aiTestIssue(t, h, other.Token, st.TimelineID, 201)
	ctx = aiTestPrincipal(t, s, replacement.Token)
	aiTestCall(t, h, owner.Token, "DELETE", "/api/v1/devices/"+other.Device.ID, "", 204)
	aiTestGrant(t, s, ctx, ErrUnauthorized)
	live := aiTestStatus(t, h, owner.Token)
	if live.Revision == after.Revision {
		t.Fatal("owner cascade did not fence binding")
	}
	staleDevice := context.WithValue(t.Context(), deviceContextKey{}, other.Device)
	if _, err := s.toggleAI(staleDevice, false, live.Revision); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("stale device toggle: %v", err)
	}
	if _, err := s.issueIntegration(staleDevice, other.Device.ID, "stale", aiBridgeScope, st.TimelineID); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("stale device mint: %v", err)
	}
}
