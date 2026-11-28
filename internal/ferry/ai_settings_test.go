package ferry

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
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

func TestLocalAIStartupPolicy(t *testing.T) {
	a, b := strings.Repeat("a", 32), strings.Repeat("b", 32)
	for _, value := range []string{"", "*", "first", strings.ToUpper(a), a + ",unknown", a + ","} {
		if len(parseAIOperators(value)) != 0 {
			t.Fatalf("accepted malformed operator config %q", value)
		}
	}
	if ids := parseAIOperators(" " + a + ", " + b + "," + a); len(ids) != 2 || !ids[a] || !ids[b] {
		t.Fatal("valid allowlist not recognized")
	}
	dir := t.TempDir()
	t.Setenv("FERRY_AI_OPERATOR_DEVICE_IDS", "")
	s := openIntegrationStore(t, dir)
	h := NewHandler(s, HandlerOptions{})
	first := catalogJoin(t, h)
	peer := catalogJoin(t, h)
	st := aiTestStatus(t, h, first.Token)
	if st.CanOperate || st.Enabled || st.Online || st.TimelineID != "" || st.TimelineName != "" || !validID(st.Revision) || st.Commands == nil {
		t.Fatalf("default status = %+v", st)
	}
	aiTestToggle(t, h, first.Token, st.Revision, true, 403)
	t.Setenv("FERRY_AI_OPERATOR_DEVICE_IDS", peer.Device.ID)
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = openIntegrationStore(t, dir)
	h = NewHandler(s, HandlerOptions{})
	allowed := aiTestStatus(t, h, peer.Token)
	if !allowed.CanOperate || allowed.Enabled || aiTestStatus(t, h, first.Token).CanOperate {
		t.Fatal("restart did not load operator policy")
	}
	r := aiTestCall(t, h, peer.Token, "GET", "/api/v1/session", "", 200)
	if r.Header().Get("X-Ferry-Local-AI") != "1" {
		t.Fatal("missing capability")
	}
	for _, b := range []string{`{}`, `{"enabled":true,"revision":null}`, fmt.Sprintf(`{"enabled":null,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":true,"Enabled":true,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":false,"enabled":true,"revision":%q}`, st.Revision)} {
		aiTestCall(t, h, peer.Token, "PUT", localAIPath, b, 400)
	}
}

func TestLocalAIToggleAndCatalogFence(t *testing.T) {
	h, s := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	peer := catalogJoin(t, h)
	s.aiOperators = map[string]bool{owner.Device.ID: true}
	catalogCreate(t, h, owner.Token, "aGeNt")
	catalogCreate(t, h, owner.Token, "aGent (2)")
	st := aiTestStatus(t, h, owner.Token)
	// Race two acknowledgements for the same requested transition. They must
	// return the same managed identity and generation, not adopt either name.
	start := make(chan struct{})
	replies := make(chan *httptest.ResponseRecorder, 2)
	for range 2 {
		go func() {
			<-start
			replies <- authenticatedRequest(t, h, "PUT", localAIPath, fmt.Sprintf(`{"enabled":true,"revision":%q}`, st.Revision), owner.Token)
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
	if off.Enabled || off.TimelineID != a.TimelineID || off.Revision == a.Revision || catalogGet(t, h, peer.Token, a.TimelineID).MessageCount != 1 {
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
	clear := func() {
		t.Helper()
		detail := catalogGet(t, h, peer.Token, a.TimelineID)
		aiTestCall(t, h, peer.Token, "POST", base+"/clear", catalogPhrase("Delete all", detail.Revision), 200)
	}
	for range 2 {
		before := aiTestStatus(t, h, owner.Token)
		clear()
		after := aiTestStatus(t, h, owner.Token)
		if !after.Enabled || after.TimelineID != a.TimelineID || before.Revision == after.Revision {
			t.Fatal("clear did not advance AI binding")
		}
		aiTestToggle(t, h, owner.Token, before.Revision, true, 409)
	}
	detail := catalogGet(t, h, peer.Token, a.TimelineID)
	aiTestCall(t, h, peer.Token, "DELETE", base, catalogPhrase("Delete timeline", detail.Revision), 200)
	gone := aiTestStatus(t, h, owner.Token)
	if gone.Enabled || gone.TimelineID != "" || gone.TimelineName != "" {
		t.Fatal("deleted binding survived")
	}
	fresh := aiTestToggle(t, h, owner.Token, gone.Revision, true, 200)
	if fresh.TimelineID == a.TimelineID || fresh.TimelineName != a.TimelineName {
		t.Fatal("deleted binding was reused")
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
	h, s := newRawTestApp(t, false)
	owner, other, ordinary := catalogJoin(t, h), catalogJoin(t, h), catalogJoin(t, h)
	s.aiOperators = map[string]bool{owner.Device.ID: true, other.Device.ID: true}
	st := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	path := catalogPath + "/" + st.TimelineID + "/interactions"
	invoke := fmt.Sprintf(`{"id":"%s","revision":%q,"kind":"prompt","text":"test"}`, oldMessageID, st.Revision)
	aiTestCall(t, h, ordinary.Token, "POST", path, invoke, 403)
	aiTestCall(t, h, owner.Token, "POST", catalogPath+"/default/interactions", invoke, 404)
	for _, body := range []string{`{"name":"Pi","scope":"ai_bridge"}`, `{"name":"Pi","scope":"ai_bridge","timeline_id":"default"}`, `{"name":"Pi","scope":"read","timeline_id":""}`} {
		aiTestCall(t, h, owner.Token, "POST", integrationSettingsPath, body, 400)
	}
	aiTestIssue(t, h, ordinary.Token, st.TimelineID, 403)
	aiTestIssue(t, h, owner.Token, oldMessageID, 404)
	bridge := aiTestIssue(t, h, owner.Token, st.TimelineID, 201)
	if bridge.TimelineID != st.TimelineID {
		t.Fatal("missing immutable grant association")
	}
	aiTestIssue(t, h, other.Token, st.TimelineID, 409)
	const claim = "/api/v1/ai/claim"
	poll := fmt.Sprintf(`{"client_id":%q,"busy":false}`, oldFileID)
	for _, scope := range []string{"read", "read_write"} {
		var generic issuedIntegration
		decodeResponse(t, aiTestCall(t, h, owner.Token, "POST", integrationSettingsPath, fmt.Sprintf(`{"scope":%q,"name":"generic"}`, scope), 201), &generic)
		for _, ep := range []string{claim, "/api/v1/ai/result", "/api/v1/ai/menu", path} {
			aiTestCall(t, h, generic.Token, "POST", ep, `{}`, 403)
		}
		aiTestCall(t, h, generic.Token, "GET", localAIPath, "", 403)
		aiTestCall(t, h, generic.Token, "GET", catalogPath+"/"+st.TimelineID+"/messages", "", 200)
	}
	for _, ep := range []string{claim, "/api/v1/ai/result", "/api/v1/ai/menu"} {
		aiTestCall(t, h, owner.Token, "POST", ep, `{}`, 403)
	}
	for _, op := range []struct{ method, path string }{{"GET", catalogPath}, {"GET", localAIPath}, {"GET", "/api/v1/session"}, {"GET", catalogPath + "/" + st.TimelineID + "/messages"}, {"POST", "/api/v1/messages/text"}, {"POST", path}, {"POST", integrationSettingsPath}} {
		aiTestCall(t, h, bridge.Token, op.method, op.path, "", 403)
	}
	aiTestCall(t, h, bridge.Token, "POST", claim, poll, 200)
	if !aiTestStatus(t, h, ordinary.Token).Online {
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
	off := aiTestToggle(t, h, owner.Token, changed.Revision, false, 200)
	aiTestGrant(t, s, ctx, errAIDisabled)
	aiTestCall(t, h, owner.Token, "POST", tail+"/regenerate", "", 409)
	aiTestToggle(t, h, owner.Token, off.Revision, true, 200)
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
