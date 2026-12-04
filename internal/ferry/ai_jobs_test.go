package ferry

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
)

type aiFixture struct {
	t                          *testing.T
	h                          http.Handler
	store                      *Store
	owner, peer                claimResponse
	token, grant, client, root string
	settings                   localAIStatus
}

func newJobsFixture(t *testing.T) *aiFixture {
	t.Helper()
	h, s := newRawTestApp(t, false)
	f := &aiFixture{t: t, h: h, store: s, client: testAIID(t)}
	f.peer = joinTestDevice(t, h, "Peer")
	f.owner = joinTestDevice(t, h, "Owner") // need not be the first device
	f.status()
	if f.settings.Enabled || !f.settings.CanOperate || f.settings.TimelineID != "" {
		t.Fatal("fresh installation did not offer opt-in AI to a joined device")
	}
	f.toggle(true)
	f.root = "/api/v1/timelines/" + f.settings.TimelineID
	r := f.req("POST", integrationSettingsPath, f.owner.Token, map[string]any{"name": "fixture", "scope": "ai_bridge", "timeline_id": f.settings.TimelineID}, 201)
	var token issuedIntegration
	decodeResponse(t, r, &token)
	f.token = token.Token
	f.grant = token.ID
	return f
}
func testAIID(t *testing.T) string {
	t.Helper()
	id, err := newID()
	if err != nil {
		t.Fatal(err)
	}
	return id
}
func (f *aiFixture) req(method, path, token string, body any, status int) *httptest.ResponseRecorder {
	f.t.Helper()
	raw := ""
	if body != nil {
		b, err := json.Marshal(body)
		if err != nil {
			f.t.Fatal(err)
		}
		raw = string(b)
	}
	r := authenticatedRequest(f.t, f.h, method, path, raw, token)
	if r.Code != status {
		f.t.Fatalf("%s %s: expected %d; got %d", method, path, status, r.Code)
	}
	return r
}
func (f *aiFixture) status() {
	f.t.Helper()
	r := f.req("GET", "/api/v1/settings/local-ai", f.owner.Token, nil, 200)
	decodeResponse(f.t, r, &f.settings)
}
func (f *aiFixture) toggle(enabled bool) {
	f.t.Helper()
	r := f.req("PUT", "/api/v1/settings/local-ai", f.owner.Token, map[string]any{"revision": f.settings.Revision, "enabled": enabled}, 200)
	decodeResponse(f.t, r, &f.settings)
}
func (f *aiFixture) claim(busy bool, status int) *aiJob {
	f.t.Helper()
	return f.poll(busy, status).Job
}
func (f *aiFixture) poll(busy bool, status int) aiClaimValue {
	f.t.Helper()
	r := f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": busy}, status)
	var c aiClaimValue
	if status == 200 {
		decodeResponse(f.t, r, &c)
		if c.Generation != f.settings.Revision {
			f.t.Fatal("claim has wrong generation")
		}
	}
	return c
}
func (f *aiFixture) start() {
	f.t.Helper()
	if f.claim(false, 200) != nil {
		f.t.Fatal("first poll dispatched work")
	}
	f.status()
	if !f.settings.Online {
		f.t.Fatal("missing heartbeat")
	}
}
func (f *aiFixture) input(kind, value string) map[string]any {
	key := "text"
	if kind == "action" {
		key = "callback_data"
	}
	return map[string]any{"id": testAIID(f.t), "revision": f.settings.Revision, "kind": kind, key: value}
}
func (f *aiFixture) submit(kind, value string) string {
	f.t.Helper()
	q := f.input(kind, value)
	f.req("POST", f.root+"/interactions", f.owner.Token, q, 201)
	return q["id"].(string)
}
func (f *aiFixture) receipt(id string) string {
	f.t.Helper()
	r := f.req("GET", f.root+"/interactions/"+id, f.owner.Token, nil, 200)
	var v aiReceiptValue
	decodeResponse(f.t, r, &v)
	return v.State
}
func (f *aiFixture) resultBody(job *aiJob, text string) map[string]any {
	f.t.Helper()
	if job == nil {
		f.t.Fatal("expected a claim")
	}
	return map[string]any{"client_id": f.client, "generation": f.settings.Revision, "id": job.ID, "lease": job.Lease, "text": text}
}
func (f *aiFixture) publish(p map[string]any, status int) string {
	f.t.Helper()
	r := f.req("POST", "/api/v1/ai/result", f.token, p, status)
	if status != 200 {
		return ""
	}
	var v struct {
		ID string `json:"message_id"`
	}
	decodeResponse(f.t, r, &v)
	if !validID(v.ID) {
		f.t.Fatal("invalid publication receipt")
	}
	return v.ID
}
func (f *aiFixture) history() []Message {
	f.t.Helper()
	r := f.req("GET", f.root+"/messages?history=timeline", f.owner.Token, nil, 200)
	var p historyPage
	decodeResponse(f.t, r, &p)
	return p.Messages
}
func (f *aiFixture) menu(id string, version int64, keyboard aiKeyboard, status int) int64 {
	f.t.Helper()
	r := f.req("POST", "/api/v1/ai/menu", f.token, map[string]any{"client_id": f.client, "generation": f.settings.Revision, "message_id": id, "expected_edit_sequence": version, "inline_keyboard": keyboard}, status)
	var v struct {
		Edit int64 `json:"edit_sequence"`
	}
	if status == 200 {
		decodeResponse(f.t, r, &v)
	}
	return v.Edit
}

var aiTestChoices = aiKeyboard{{{Text: "Details", Prompt: "secret follow-up details"}, {Text: "Shorter", Prompt: "secret follow-up shorter"}}}

// Start with a fresh server and use only HTTP: join, enable, issue, then
// hand just the bridge bearer (not the device session) to the connector.
func TestLocalAIProvisioningWithoutEnrollment(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	q := f.input("prompt", "from another device")
	f.req("POST", f.root+"/interactions", f.peer.Token, q, 201)
	job := f.claim(false, 200)
	if job == nil || job.ID != q["id"] || job.Text != q["text"] {
		t.Fatal("connector did not claim the peer's prompt")
	}
	late := f.resultBody(job, "late reply")
	tail := integrationSettingsPath + "/" + f.grant
	var rotated issuedIntegration
	decodeResponse(t, f.req("POST", tail+"/regenerate", f.owner.Token, nil, 200), &rotated)
	f.claim(false, 401)
	if rotated.ID != f.grant || rotated.Scope != aiBridgeScope || rotated.TimelineID != f.settings.TimelineID {
		t.Fatal("rotation changed the grant")
	}
	f.token = rotated.Token
	f.publish(late, 409) // even the new credential cannot settle the old lease
	f.status()
	f.client = testAIID(t)
	f.start()
	f.req("DELETE", tail, f.owner.Token, nil, 204)
	f.claim(false, 401)
	if aiTestStatus(t, f.h, f.peer.Token).Online {
		t.Fatal("revoked connector still online")
	}
}

func TestAIJobsRoundTrip(t *testing.T) {
	f := newJobsFixture(t)
	path := f.root + "/interactions"
	q := f.input("prompt", "first text")
	f.req("POST", path, f.owner.Token, q, 409)
	f.start()
	literal := map[string]string{"text": "/status"}
	f.req("POST", "/api/v1/messages/text", f.owner.Token, literal, 201)
	f.req("POST", f.root+"/messages/text", f.owner.Token, literal, 201)
	if f.claim(false, 200) != nil {
		t.Fatal("regular messages invoked AI")
	}
	f.submit("command", "/status")
	status := f.claim(true, 200)
	if status == nil || status.Kind != "command" || status.Text != "/status" {
		t.Fatal("status not dispatched as command")
	}
	f.publish(f.resultBody(status, "Pi idle"), 200)
	f.req("POST", path, f.owner.Token, q, 201)
	f.req("POST", path, f.owner.Token, q, 200)
	f.req("POST", path, f.peer.Token, q, 409)
	f.req("GET", path+"/"+q["id"].(string), f.peer.Token, nil, 404)
	q["text"] = "changed"
	f.req("POST", path, f.owner.Token, q, 409)
	job := f.claim(false, 200)
	if job == nil || job.Kind != "prompt" || job.Text != "first text" {
		t.Fatal("not the admitted input")
	}
	f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": testAIID(t), "busy": false}, 409)
	p := f.resultBody(job, "Done.")
	p["inline_keyboard"] = aiTestChoices
	id := f.publish(p, 200)
	if id != f.publish(p, 200) {
		t.Fatal("publication retry made another reply")
	}
	p["text"] = "different"
	f.publish(p, 409)
	msgs := f.history()
	m := msgs[0]
	if !m.Agent || m.IsCurrentDevice || m.ID != id || m.Kind != KindText || *m.Text != "Done." || m.ReplyMarkup == nil || len(m.ReplyMarkup.Keyboard[0]) != 2 {
		t.Fatalf("bad assistant message: %+v", m)
	}
	if msgs[1].Agent || !msgs[1].IsCurrentDevice {
		t.Fatal("bad source attribution")
	}
	for _, suffix := range []string{"/messages", "/messages?history=timeline", "/search?q=Done", "/export"} {
		if strings.Contains(f.req("GET", f.root+suffix, f.owner.Token, nil, 200).Body.String(), "secret follow-up") {
			t.Fatal("private callback prompt leaked", suffix)
		}
	}
	if strings.Contains(f.req("GET", f.root+"/search?q=Done", f.owner.Token, nil, 200).Body.String(), "callback_data") {
		t.Fatal("search returned actionable controls")
	}
	cb := m.ReplyMarkup.Keyboard[0][1].Callback
	click := f.input("action", cb)
	f.req("POST", path, f.owner.Token, click, 201)
	f.req("POST", path, f.owner.Token, click, 200)
	f.req("POST", path, f.peer.Token, f.input("action", cb), 409)
	act := f.claim(false, 200)
	if act == nil || act.Kind != "action" || act.Text != "secret follow-up shorter" {
		t.Fatal("click did not resolve to registered prompt")
	}
	f.publish(f.resultBody(act, "Short."), 200)
	if len(f.history()) != 7 || *f.history()[1].Text != "Shorter" {
		t.Fatal("must record a single user choice")
	}
	var edits editPage
	decodeResponse(t, f.req("GET", f.root+"/messages?after_edit=0", f.peer.Token, nil, 200), &edits)
	if len(edits.Edits) != 1 || edits.Edits[0].ID != id || edits.Edits[0].ReplyMarkup != nil {
		t.Fatal("consumption did not publish menu removal")
	}
	f.req("POST", "/api/v1/timelines/default/interactions", f.owner.Token, f.input("action", cb), 404)
	if f.claim(false, 200) != nil {
		t.Fatal("unexpected duplicate job")
	}
}

func TestAIJobsGuardedEditAndRecall(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	f.submit("prompt", "one")
	job := f.claim(false, 200)
	source := f.history()[0]
	f.req("PUT", f.root+"/messages/"+source.ID+"/text", f.peer.Token, map[string]any{"text": "two", "expected_edit_sequence": 0}, 200)
	f.publish(f.resultBody(job, "late"), 409)
	if f.receipt(job.ID) != "unknown" {
		t.Fatal("edited in-flight outcome must stay uncertain")
	}
	id := f.submit("prompt", "recalled before dispatch")
	source = f.history()[0]
	f.req("DELETE", f.root+"/messages/"+source.ID, f.peer.Token, nil, 200)
	if f.claim(false, 200) != nil || f.receipt(id) != "cancelled" {
		t.Fatal("recalled job was not cancelled")
	}
	f.submit("prompt", "new")
	job = f.claim(false, 200)
	p := f.resultBody(job, "reply")
	reply := f.publish(p, 200)
	f.menu(f.history()[1].ID, 0, aiTestChoices, 409)
	ordinary, err := f.store.CreateTextForDevice(t.Context(), f.peer.Device, "Default")
	if err != nil {
		t.Fatal(err)
	}
	f.menu(ordinary.ID, 0, aiTestChoices, 409)
	seq := f.menu(reply, 0, aiTestChoices, 200)
	f.menu(reply, 0, aiTestChoices, 409)
	m := f.history()[0]
	if m.EditSequence != seq || *m.Text != "reply" {
		t.Fatal("menu update changed reply text or lost edit cursor")
	}
	cb := m.ReplyMarkup.Keyboard[0][0].Callback
	f.req("PUT", f.root+"/messages/"+reply+"/text", f.peer.Token, map[string]any{"text": "human edit", "expected_edit_sequence": seq}, 200)
	m = f.history()[0]
	if m.ReplyMarkup != nil {
		t.Fatal("edit retained old markup")
	}
	f.menu(reply, m.EditSequence, aiTestChoices, 409)
	f.req("POST", f.root+"/interactions", f.peer.Token, f.input("action", cb), 409)
	f.req("DELETE", f.root+"/messages/"+reply, f.peer.Token, nil, 200)
	f.publish(p, 409)
}

func TestAIJobsControlWhileBusy(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	f.submit("prompt", "active")
	active := f.claim(false, 200)
	wait := f.submit("prompt", "wait")
	if f.claim(false, 200) != nil {
		t.Fatal("second active prompt")
	}
	f.submit("command", "/abort")
	abort := f.poll(true, 200)
	if abort.Job == nil || abort.Job.Text != "/abort" || abort.QueueCount != 1 {
		t.Fatal("abort consumed queue")
	}
	if f.receipt(wait) != "queued" {
		t.Fatal("abort discarded waiting job")
	}
	f.publish(f.resultBody(active, "aborted"), 200)
	if f.claim(false, 200) != nil {
		t.Fatal("new prompt before control settlement")
	}
	f.publish(f.resultBody(abort.Job, "abort confirmed"), 200)
	active = f.claim(false, 200)
	if active == nil || active.ID != wait {
		t.Fatal("waiting turn not resumed")
	}
	wait = f.submit("prompt", "not after stop")
	f.submit("command", "/stop")
	stop := f.poll(true, 200)
	if stop.Job == nil || stop.Job.Text != "/stop" || stop.QueueCount != 0 || stop.Cleared == nil || *stop.Cleared != 1 || f.receipt(wait) != "cancelled" {
		t.Fatal("stop did not clear waiting turn")
	}
	f.publish(f.resultBody(active, "interrupted"), 200)
	f.publish(f.resultBody(stop.Job, "stop confirmed"), 200)
	if f.claim(false, 200) != nil {
		t.Fatal("stopped work returned")
	}
}

func TestAIJobsSurviveDeniedTimelineRemoval(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	f.submit("prompt", "active")
	job := f.claim(false, 200)
	waiting := f.submit("prompt", "waiting")
	detail := catalogGetDetail(t, f.h, f.owner.Token, f.settings.TimelineID, true)
	f.req("DELETE", f.root, f.peer.Token, map[string]string{"confirmation": "Delete timeline", "revision": detail.Revision}, 409)
	f.publish(f.resultBody(job, "still current"), 200)
	if next := f.claim(false, 200); next == nil || next.ID != waiting {
		t.Fatal("denied removal disturbed waiting work")
	}
}

func TestAIJobsLifecycleFences(t *testing.T) {
	for _, mode := range []string{"disable", "rotate", "revoke", "restart", "clear", "operator revoked", "timeout"} {
		t.Run(mode, func(t *testing.T) {
			f := newJobsFixture(t)
			f.start()
			q := f.input("prompt", "active")
			f.req("POST", f.root+"/interactions", f.peer.Token, q, 201)
			job := f.claim(false, 200)
			p := f.resultBody(job, "late answer")
			wait := f.submit("prompt", "waiting")
			oldClient := f.client
			status := 409
			switch mode {
			case "disable":
				f.toggle(false)
				f.toggle(true)
			case "rotate":
				r := f.req("POST", integrationSettingsPath+"/"+f.grant+"/regenerate", f.owner.Token, nil, 200)
				f.publish(p, 401)
				var token issuedIntegration
				decodeResponse(t, r, &token)
				f.token = token.Token
			case "revoke":
				f.req("DELETE", integrationSettingsPath+"/"+f.grant, f.owner.Token, nil, 204)
				status = 401
			case "restart":
				dir := filepath.Dir(f.store.blobsDir)
				s, err := OpenStore(t.Context(), dir)
				if err != nil {
					t.Fatal(err)
				}
				defer s.Close()
				f.store = s
				f.h = NewHandler(s, HandlerOptions{})
			case "clear":
				info := catalogGetDetail(t, f.h, f.owner.Token, f.settings.TimelineID, true)
				f.req("POST", f.root+"/clear", f.owner.Token, map[string]any{"confirmation": "Delete all", "revision": info.Revision}, 200)
			case "operator revoked":
				f.req("DELETE", "/api/v1/devices/"+f.peer.Device.ID, f.owner.Token, nil, 204)
			case "timeout":
				_, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`)
				if err != nil {
					t.Fatal(err)
				}
			}
			f.publish(p, status)
			if mode == "timeout" {
				// Even the refused publication must commit the timeout fence.
				var heartbeat int64
				if err := f.store.db.QueryRow(`SELECT heartbeat FROM ai_clients WHERE client=?`, oldClient).Scan(&heartbeat); err != nil || heartbeat != 0 {
					t.Fatal("timeout rolled back on rejection", err)
				}
			}
			if mode == "clear" {
				f.req("GET", f.root+"/interactions/"+wait, f.owner.Token, nil, 404)
			}
			if mode == "operator revoked" {
				return
			}
			if mode != "clear" && f.receipt(wait) != "cancelled" {
				t.Fatal("stale waiting work survived")
			}
			if mode == "revoke" {
				return
			}
			f.status()
			if f.settings.Online {
				t.Fatal("stale heartbeat was reused")
			}
			if f.claim(false, 409) != nil {
				t.Fatal("old client became current")
			}
			f.client = testAIID(t)
			f.start()
			if f.claim(false, 200) != nil {
				t.Fatal("backlog ran in new session")
			}
			f.client = oldClient
			f.publish(p, 409)
		})
	}
}

func TestAIJobsValidationAndCapacity(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	for i := 0; i < 16; i++ {
		f.submit("prompt", fmt.Sprint(i))
	}
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("prompt", "full"), 429)
	f.submit("command", "/stop")
	stop := f.claim(false, 200)
	f.publish(f.resultBody(stop, "stopped"), 200)
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("command", "/new"), 400)
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("prompt", f.token), 400)
	f.submit("prompt", "menu test")
	job := f.claim(false, 200)
	p := f.resultBody(job, "ok")
	for _, bad := range []any{nil, []any{nil}, []any{[]any{map[string]string{"url": "file:invalid", "text": "bad"}}}, aiKeyboard{{{Text: "a", Prompt: strings.Repeat("a", 4097)}}}} {
		p["inline_keyboard"] = bad
		f.publish(p, 400)
	}
	delete(p, "inline_keyboard")
	p["text"] = strings.Repeat("a", MaxTextBytes+1)
	f.publish(p, 413)
	p["text"] = "accepted"
	f.publish(p, 200)
}
