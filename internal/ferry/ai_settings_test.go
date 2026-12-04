package ferry

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"slices"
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

func TestLocalAIJoinedDevicesOperateAcrossRestart(t *testing.T) {
	dir := t.TempDir()
	s := openIntegrationStore(t, dir)
	h := NewHandler(s, HandlerOptions{})
	first := catalogJoin(t, h)
	peer := catalogJoin(t, h)
	st := aiTestStatus(t, h, first.Token)
	if !st.CanOperate || st.Enabled || st.Online || st.TimelineID != "" || st.TimelineName != "" || !validID(st.Revision) || st.Commands == nil {
		t.Fatalf("default status = %+v", st)
	}
	on := aiTestToggle(t, h, first.Token, st.Revision, true, 200)
	aiTestIssue(t, h, first.Token, on.TimelineID, 201)
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	h = NewHandler(openIntegrationStore(t, dir), HandlerOptions{})
	kept := aiTestStatus(t, h, peer.Token)
	if !kept.CanOperate || !kept.Enabled || kept.TimelineID != on.TimelineID || !aiTestStatus(t, h, first.Token).CanOperate {
		t.Fatalf("restart changed the binding or who may operate it: %+v", kept)
	}
	r := aiTestCall(t, h, peer.Token, "GET", "/api/v1/session", "", 200)
	if r.Header().Get("X-Ferry-Local-AI") != "1" {
		t.Fatal("missing capability")
	}
	for _, b := range []string{`{}`, `{"enabled":true,"revision":null}`, fmt.Sprintf(`{"enabled":null,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":true,"Enabled":true,"revision":%q}`, st.Revision), fmt.Sprintf(`{"enabled":false,"enabled":true,"revision":%q}`, st.Revision)} {
		aiTestCall(t, h, peer.Token, "PUT", localAIPath, b, 400)
	}
	// A device that did not enable AI or issue its token may still switch it off.
	if off := aiTestToggle(t, h, peer.Token, kept.Revision, false, 200); off.Enabled || !off.CanOperate || off.TimelineID != on.TimelineID {
		t.Fatalf("peer toggle = %+v", off)
	}
}

func TestLocalAIToggleAndCatalogFence(t *testing.T) {
	h, s := newRawTestApp(t, false)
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
	// The managed identity does not change the server-wide preview default.
	if enabled, err := s.linkPreviewsEnabled(t.Context()); err != nil || enabled {
		t.Fatalf("Agent setup enabled link previews: %v %v", enabled, err)
	}
	// Link eligibility is independent of the shared preview switch.
	if err := s.checkPreviewLink(withTimeline(t.Context(), a.TimelineID), peer.Device.ID, msg.ID, *msg.Text); err != nil {
		t.Fatalf("managed preview %v", err)
	}
	aiTestToggle(t, h, owner.Token, st.Revision, false, 409)
	off := aiTestToggle(t, h, owner.Token, a.Revision, false, 200)
	if off.Enabled || off.TimelineID != a.TimelineID || off.Revision == a.Revision || catalogGetDetail(t, h, peer.Token, a.TimelineID, true).MessageCount != 1 {
		t.Fatalf("disable lost identity/history: %+v", off)
	}
	if err := s.checkPreviewLink(withTimeline(t.Context(), off.TimelineID), peer.Device.ID, msg.ID, *msg.Text); err != nil {
		t.Fatalf("disabled managed timeline preview %v", err)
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
