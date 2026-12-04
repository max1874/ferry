package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/http"
	"testing"
)

type commandFixture struct {
	t                                   *testing.T
	store                               *Store
	server                              *server
	owner, peer                         Device
	operator, connector                 context.Context
	timeline, generation, client, grant string
}

func newCommandFixture(t *testing.T) *commandFixture {
	t.Helper()
	store := openTestStore(t)
	owner := integrationTestDevice(t, store)
	peer, err := store.CreateDevice(t.Context(), "Peer", [32]byte{42})
	if err != nil {
		t.Fatal(err)
	}
	ctx := context.WithValue(t.Context(), deviceContextKey{}, owner)
	status, _, err := store.readAIStatus(ctx, store.db)
	if err != nil {
		t.Fatal(err)
	}
	status, err = store.toggleAI(ctx, true, status.Revision)
	if err != nil {
		t.Fatal(err)
	}
	issued, err := store.issueIntegration(ctx, owner.ID, "Internal fixture", aiBridgeScope, status.TimelineID)
	if err != nil {
		t.Fatal(err)
	}
	device, credential, err := store.integrationLogin(ctx, issued.Token)
	if err != nil {
		t.Fatal(err)
	}
	bridge := context.WithValue(t.Context(), deviceContextKey{}, device)
	bridge = context.WithValue(bridge, integrationContextKey{}, credential)
	f := &commandFixture{t: t, store: store, server: &server{store: store}, owner: owner, peer: peer,
		operator: withTimeline(ctx, status.TimelineID), connector: bridge,
		timeline: status.TimelineID, generation: status.Revision, client: replyTestID(t), grant: issued.ID}
	c, err := f.next(false)
	if err != nil || c.Job != nil {
		t.Fatalf("first activation dispatched work: %+v, %v", c, err)
	}
	return f
}

func (f *commandFixture) input(kind, text string) aiInvocation {
	return aiInvocation{ID: replyTestID(f.t), Revision: f.generation, Kind: kind, Text: text}
}
func (f *commandFixture) admit(device Device, q aiInvocation) (aiReceiptValue, error) {
	if err := q.validate(); err != nil {
		return aiReceiptValue{}, err
	}
	ctx := context.WithValue(f.operator, deviceContextKey{}, device)
	result, _, err := f.server.aiTransaction(ctx, false, func(ctx context.Context, tx *sql.Tx, timeline, generation string) (any, int, error) {
		receipt, _, err := f.store.aiAdmit(ctx, tx, device, timeline, generation, q)
		return receipt, 201, err
	})
	if err != nil {
		return aiReceiptValue{}, err
	}
	return result.(aiReceiptValue), nil
}
func (f *commandFixture) next(busy bool) (aiClaimValue, error) {
	result, _, err := f.server.aiTransaction(f.connector, true, func(ctx context.Context, tx *sql.Tx, _, generation string) (any, int, error) {
		claim, err := f.store.aiNext(ctx, tx, generation, f.client, busy, 2, true)
		return claim, 200, err
	})
	if err != nil {
		return aiClaimValue{}, err
	}
	return result.(aiClaimValue), nil
}
func (f *commandFixture) publication(job *aiJob, text string) aiPublication {
	f.t.Helper()
	if job == nil {
		f.t.Fatal("expected a claimed job")
	}
	return aiPublication{Client: f.client, Generation: f.generation, ID: job.ID, Lease: job.Lease, Text: text}
}
func (f *commandFixture) publish(p aiPublication) (string, error) {
	if err := p.validate(); err != nil {
		return "", err
	}
	body, _, err := f.server.aiPublishCommitted(f.connector, p)
	if err != nil {
		return "", err
	}
	return body.(map[string]string)["message_id"], nil
}

func TestCommandInfrastructureHasNoPublicActivation(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Owner")
	for _, path := range []string{"/api/v1/settings/local-ai", "/api/v1/ai/claim"} {
		method := http.MethodGet
		if path == "/api/v1/ai/claim" {
			method = http.MethodPost
		}
		assertStatus(t, authenticatedRequest(t, h, method, path, "{}", owner.Token), http.StatusNotFound)
	}
	response := authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", owner.Token)
	assertStatus(t, response, http.StatusOK)
	if response.Header().Get("X-Ferry-Local-AI") != "" {
		t.Fatal("advertised dormant infrastructure")
	}
	body := fmt.Sprintf(`{"name":"premature","scope":"ai_bridge","timeline_id":%q}`, replyTestID(t))
	assertStatus(t, authenticatedRequest(t, h, http.MethodPost, integrationSettingsPath, body, owner.Token), http.StatusBadRequest)
	var enabled bool
	var jobs, bindings int
	err := store.db.QueryRow(`SELECT enabled,(SELECT count(*) FROM ai_jobs),(SELECT count(*) FROM ai_binding WHERE timeline_id IS NOT NULL) FROM ai_binding`).Scan(&enabled, &jobs, &bindings)
	if err != nil || enabled || jobs != 0 || bindings != 0 {
		t.Fatalf("public calls activated work: %v %d %d %v", enabled, jobs, bindings, err)
	}
}

func TestCommandProvenanceAndConcurrentOneShotMenu(t *testing.T) {
	f := newCommandFixture(t)
	q := f.input("prompt", "/stop")
	if _, err := f.admit(f.owner, q); err != nil {
		t.Fatal(err)
	}
	if _, err := f.admit(f.owner, q); err != nil {
		t.Fatal("lost admission acknowledgement", err)
	}
	c, err := f.next(false)
	if err != nil || c.Job == nil || c.Job.Kind != "prompt" || c.Job.Text != "/stop" {
		t.Fatalf("literal prompt acquired control authority: %+v %v", c, err)
	}
	p := f.publication(c.Job, "Choose a follow-up")
	p.Keyboard = aiKeyboard{{{Text: "Status", Command: "/status"}}}
	if _, err := f.publish(p); !errors.Is(err, ErrInvalid) {
		t.Fatalf("model minted native authority: %v", err)
	}
	p.Keyboard = aiKeyboard{{{Text: "First", Prompt: "/stop"}, {Text: "Second", Prompt: "other literal"}}}
	id, err := f.publish(p)
	if err != nil {
		t.Fatal(err)
	}
	if again, err := f.publish(p); err != nil || again != id {
		t.Fatalf("publication acknowledgement created another reply: %q %v", again, err)
	}
	m, err := f.store.messageByID(f.operator, id)
	if err != nil || !m.Agent || m.SenderID != "" || m.ReplyMarkup == nil {
		t.Fatalf("reply provenance: %+v %v", m, err)
	}
	buttons := m.ReplyMarkup.Keyboard[0]
	type result struct {
		q       aiInvocation
		receipt aiReceiptValue
		err     error
	}
	start := make(chan struct{})
	results := make(chan result, 2)
	for i, device := range []Device{f.owner, f.peer} {
		q := f.input("action", "")
		q.Callback = buttons[i].Callback
		go func(device Device, q aiInvocation) {
			<-start
			r, err := f.admit(device, q)
			results <- result{q, r, err}
		}(device, q)
	}
	close(start)
	a, b := <-results, <-results
	if a.err != nil {
		a, b = b, a
	}
	if a.err != nil || !errors.Is(b.err, errAIStale) {
		t.Fatalf("menu was not one-shot: %v / %v", a.err, b.err)
	}
	m, err = f.store.messageByID(f.operator, id)
	if err != nil || m.ReplyMarkup != nil {
		t.Fatalf("spent menu remained live: %+v %v", m, err)
	}
	c, err = f.next(false)
	if err != nil || c.Job == nil || c.Job.Kind != "action" {
		t.Fatalf("callback changed execution class: %+v %v", c, err)
	}
	var count int
	if err := f.store.db.QueryRow(`SELECT count(*) FROM messages WHERE timeline_id=?`, f.timeline).Scan(&count); err != nil || count != 3 {
		t.Fatalf("partial or repeated admission/publication: %d %v", count, err)
	}
	// Editing the origin after claim invalidates the outstanding private callback.
	_, err = f.store.db.Exec(`INSERT OR REPLACE INTO message_edits(message_id,edited_by,live_timeline_id) VALUES(?,'Peer',?)`, id, f.timeline)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.publish(f.publication(c.Job, "late")); !errors.Is(err, errAIStale) {
		t.Fatalf("edited origin still published: %v", err)
	}
	var state string
	if err := f.store.db.QueryRow(`SELECT state FROM ai_jobs WHERE id=?`, a.q.ID).Scan(&state); err != nil || state != "unknown" {
		t.Fatalf("claimed callback was rearmed: %s %v", state, err)
	}
}

func TestCommandBoundaryAllowsOnlyQueueInspection(t *testing.T) {
	f := newCommandFixture(t)
	boundary := f.input("command", "/new")
	if _, err := f.admit(f.owner, boundary); err != nil {
		t.Fatal(err)
	}
	if _, err := f.admit(f.owner, f.input("prompt", "next prompt")); !errors.Is(err, errAISessionBusy) {
		t.Fatalf("uncertain session accepted a turn: %v", err)
	}
	if _, err := f.admit(f.owner, f.input("command", "/queue clear")); !errors.Is(err, errAISessionBusy) {
		t.Fatalf("uncertain session accepted mutation: %v", err)
	}
	inspection := f.input("command", "/queue")
	if _, err := f.admit(f.peer, inspection); err != nil {
		t.Fatal(err)
	}
	c, err := f.next(true)
	if err != nil || c.Job == nil || c.Job.ID != inspection.ID || c.Queue == nil || !c.Queue.SessionChangePending {
		t.Fatalf("busy boundary blocked queue inspection: %+v %v", c, err)
	}
	if _, err := f.publish(f.publication(c.Job, "No waiting turns")); err != nil {
		t.Fatal(err)
	}
	c, err = f.next(false)
	if err != nil || c.Job == nil || c.Job.ID != boundary.ID {
		t.Fatalf("idle boundary did not resume: %+v %v", c, err)
	}
	if _, err := f.publish(f.publication(c.Job, "Session selected")); err != nil {
		t.Fatal(err)
	}
	if _, err := f.admit(f.owner, f.input("prompt", "new session turn")); err != nil {
		t.Fatal(err)
	}
}

func TestCommandPublicationRechecksRevokedCredential(t *testing.T) {
	f := newCommandFixture(t)
	q := f.input("prompt", "pending work")
	if _, err := f.admit(f.owner, q); err != nil {
		t.Fatal(err)
	}
	c, err := f.next(false)
	if err != nil {
		t.Fatal(err)
	}
	p := f.publication(c.Job, "stale reply")
	peerCtx := context.WithValue(f.operator, deviceContextKey{}, f.peer)
	if err := f.store.revokeIntegration(peerCtx, f.grant); err != nil {
		t.Fatal(err)
	}
	// The request carries a previously authenticated principal. Publication
	// still checks the current credential under SQLite's writer reservation.
	if _, err := f.publish(p); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked grant still published: %v", err)
	}
	var state string
	if err := f.store.db.QueryRow(`SELECT state FROM ai_jobs WHERE id=?`, q.ID).Scan(&state); err != nil || state != "unknown" {
		t.Fatalf("revocation rearmed claimed work: %s %v", state, err)
	}
	var replies int
	if err := f.store.db.QueryRow(`SELECT count(*) FROM ai_replies`).Scan(&replies); err != nil || replies != 0 {
		t.Fatalf("revoked result persisted: %d %v", replies, err)
	}
}
