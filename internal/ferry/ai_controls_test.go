package ferry

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
)

func (f *aiFixture) pollV2(busy bool) aiClaimValue {
	f.t.Helper()
	w := f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": busy, "controls_version": 2}, 200)
	var c aiClaimValue
	decodeResponse(f.t, w, &c)
	if c.Generation != f.settings.Revision {
		f.t.Fatal("unexpected generation")
	}
	return c
}
func newControlFixture(t *testing.T) *aiFixture {
	t.Helper()
	f := newJobsFixture(t)
	if f.pollV2(false).Job != nil {
		t.Fatal("first v2 claim should only activate")
	}
	return f
}
func (f *aiFixture) requireJob(busy bool, id, kind, text string, waiting int) *aiJob {
	f.t.Helper()
	c := f.pollV2(busy)
	if c.Job == nil || c.Job.ID != id || !validID(c.Job.Lease) || c.Job.Kind != kind || c.Job.Text != text || c.QueueCount != waiting {
		f.t.Fatalf("wrong claim: job=%+v waiting=%d (expected %s, %s, %d)", c.Job, c.QueueCount, kind, text, waiting)
	}
	return c.Job
}
func (f *aiFixture) runControl(text string) *aiJob {
	f.t.Helper()
	return f.requireJob(false, f.submit("command", text), "command", text, 0)
}

func TestAIControlsCatalogueAndVersionFence(t *testing.T) {
	f := newControlFixture(t)
	f.status()
	names := strings.Fields("start help sessions new disconnect status model thinking settings queue name compact continue next abort stop")
	if !f.settings.Online || len(f.settings.Commands) != len(names) {
		t.Fatal("missing live full catalogue")
	}
	for i, name := range names {
		if c := f.settings.Commands[i]; c.Command != name || c.Description == "" {
			t.Fatalf("command %d = %+v", i, c)
		}
		j := f.runControl("/" + name)
		f.publish(f.resultBody(j, "native reply"), 200)
	}
	// Web, iOS and Android show this text in their command menus; a live Pi Web
	// connector lists only the sessions explicitly shared with Ferry.
	if d := f.settings.Commands[2].Description; d != "Choose a session shared with Ferry" {
		t.Fatalf("sessions description = %q", d)
	}
	id := f.submit("command", "/model pinned/model:2")
	// Lost first response or a crossed client must not silently downgrade the
	// protocol. Neither can retrieve this extended command.
	f.claim(false, 409)
	for _, bad := range []any{0, 3, nil, "2", true} {
		f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": bad}, 400)
	}
	if f.receipt(id) != "queued" {
		t.Fatal("claim rejection dispatched a job")
	}
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
		t.Fatal(err)
	}
	f.status()
	if f.settings.Online || !reflect.DeepEqual(f.settings.Commands, aiLegacyCommands) {
		t.Fatal("stale v2 heartbeat advertised full catalogue")
	}
	f.client = testAIID(t)
	f.start()
	if !reflect.DeepEqual(f.settings.Commands, aiLegacyCommands) || f.receipt(id) != "cancelled" || f.claim(false, 200) != nil {
		t.Fatal("legacy activation inherited v2 work")
	}
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("command", "/queue clear"), 400)
	f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": 2}, 409)
	f.submit("command", "/help")
	p := f.resultBody(f.claim(false, 200), "Legacy help")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Status", Command: "/status"}}}
	f.publish(p, 400)
	p["inline_keyboard"] = aiTestChoices
	f.publish(p, 200)
}

func TestAIControlArgumentGrammar(t *testing.T) {
	for _, text := range []string{"/sessions active", "/sessions archived", "/sessions page 2", "/sessions 1", "/sessions 0123-abcd", "/name", "/name Sala  café", "/thinking minimal", "/thinking xhigh", "/thinking max", "/model LoCal:2/1", "/queue clear"} {
		c, err := parseAIControl(text, false)
		if err != nil || c.text != text {
			t.Errorf("lost valid argument %q", text)
		}
	}
	for _, text := range []string{"/pick " + strings.Repeat("a", 32), "/session", "/shell ls", "/status\n/stop", "/sessions page 0", "/sessions page 1000", "/sessions 01", "/sessions x", "/sessions ", "/model http://local/a?b", "/model " + strings.Repeat("x", 129), "/thinking very", "/queue  clear", "/name a\tb", "/name a\u2028b", "/name a\u00a0b", "/name  a", "/name a ", "/name " + strings.Repeat("é", 41), "/settings wipe", "/new yes", "/continue now", "/NEXT"} {
		if _, err := parseAIControl(text, false); err == nil {
			t.Errorf("accepted invalid command %q", text)
		}
	}
	for _, text := range []string{"/pick", "/pick ABCD", "/pick " + strings.Repeat("A", 32)} {
		if _, err := parseAIControl(text, true); err == nil {
			t.Errorf("accepted malformed ticket %q", text)
		}
	}
}

func TestAIControlsKeyboardAuthority(t *testing.T) {
	f := newControlFixture(t)
	path := f.root + "/interactions"
	pick := "/pick " + testAIID(t)
	native := aiKeyboard{{{Text: "Select", Command: pick}, {Text: "Queue", Command: "/queue"}}}
	f.req("POST", path, f.owner.Token, f.input("command", pick), 400)
	literal := "/pick " + testAIID(t) // user-supplied prompt, not the registered ticket
	model := f.requireJob(false, f.submit("prompt", literal), "prompt", literal, 0)
	p := f.resultBody(model, "Model reply")
	p["inline_keyboard"] = native
	f.publish(p, 400)
	if f.receipt(model.ID) != "claimed" || len(f.history()) != 1 {
		t.Fatal("partial publication of model control")
	}
	p["inline_keyboard"] = aiKeyboard{{{Text: "Fake selection", Prompt: pick}}}
	id := f.publish(p, 200)
	f.menu(id, 0, native, 400) // replacement cannot upgrade authority either
	h := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	a := f.requireJob(false, f.submit("action", h), "action", pick, 0)
	p = f.resultBody(a, "Literal action reply")
	p["inline_keyboard"] = native
	f.publish(p, 400)
	delete(p, "inline_keyboard")
	f.publish(p, 200)

	j := f.runControl("/sessions")
	p = f.resultBody(j, "Ferry choices")
	for _, bad := range []string{`{"text":"x"}`, `{"text":"x","prompt":"","command":"/status"}`, `{"text":"x","command":"/status","prompt":"literal"}`, `{"text":"x","command":null}`, `{"text":"x","command":""}`, `{"text":"x","command":"/help","comm\u0061nd":"/stop"}`, `{"text":"x","command":"/launch"}`, `{"text":"x","command":"/pick fake"}`, `{"text":"x","command":"/status","origin":"worker"}`} {
		p["inline_keyboard"] = json.RawMessage(`[[` + bad + `]]`)
		f.publish(p, 400)
	}
	delete(p, "inline_keyboard")
	id = f.publish(p, 200)
	f.menu(id, 0, native, 200)
	m := f.history()[0]
	for _, path := range []string{"/messages", "/search?q=Ferry", "/export"} {
		if strings.Contains(f.req("GET", f.root+path, f.owner.Token, nil, 200).Body.String(), pick) {
			t.Fatal("private control leaked", path)
		}
	}
	buttons := m.ReplyMarkup.Keyboard[0]
	q := f.input("action", buttons[0].Callback)
	f.req("POST", path, f.owner.Token, q, 201)
	f.req("POST", path, f.owner.Token, q, 200)
	f.req("POST", path, f.peer.Token, f.input("action", buttons[1].Callback), 409)
	if m := f.history()[0]; *m.Text != "Select" {
		t.Fatal("recorded private ticket in visible choice")
	}
	job := f.requireJob(false, q["id"].(string), "command", pick, 0)
	if _, err := f.store.db.Exec(`UPDATE ai_jobs SET kind='action' WHERE id=?`, job.ID); err == nil {
		t.Fatal("storage permitted kind mutation")
	}
	f.req("POST", path, f.owner.Token, q, 200)
	q["kind"] = "prompt"
	delete(q, "callback_data")
	q["text"] = pick
	f.req("POST", path, f.owner.Token, q, 409)
	// Origin edit invalidates even this correctly leased command; no result or
	// replay of its receipt may resurrect a revoked menu.
	consumed := f.history()[1]
	f.req("PUT", f.root+"/messages/"+id+"/text", f.peer.Token, map[string]any{"text": "Edited", "expected_edit_sequence": consumed.EditSequence}, 200)
	f.publish(f.resultBody(job, "late"), 409)
	if f.receipt(job.ID) != "unknown" {
		t.Fatal("stale result was not fenced")
	}
	// The physical side effect of the recalled switch is unknowable. Don't
	// admit or dispatch work against that activation's possibly new target.
	f.req("POST", path, f.owner.Token, f.input("prompt", "uncertain target"), 409)
	f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": 2}, 409)
	f.status()
	if f.settings.Online {
		t.Fatal("uncertain session still online")
	}
}

func TestAIControlsContinuationAndQueue(t *testing.T) {
	f := newControlFixture(t)
	active := f.requireJob(false, f.submit("prompt", "active"), "prompt", "active", 0)
	first := f.submit("prompt", "first")
	continuation := f.submit("command", "/continue")
	last := f.submit("prompt", "last")
	if c := f.pollV2(true); c.Job != nil || c.QueueCount != 3 {
		t.Fatal("continuation did not join FIFO")
	}
	for _, cmd := range []string{"/status", "/next", "/abort"} {
		job := f.requireJob(true, f.submit("command", cmd), "command", cmd, 3)
		f.publish(f.resultBody(job, "handled"), 200)
	}
	f.publish(f.resultBody(active, "interrupted"), 200)
	f.publish(f.resultBody(f.requireJob(false, first, "prompt", "first", 2), "done"), 200)
	c := f.requireJob(false, continuation, "command", "/continue", 1)
	p := f.resultBody(c, "continuation answer")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Stop", Command: "/stop"}}}
	f.publish(p, 400)
	f.submit("command", "/queue clear")
	clear := f.pollV2(true)
	if clear.Job == nil || clear.Job.Text != "/queue clear" || clear.Cleared == nil || *clear.Cleared != 1 || clear.QueueCount != 0 || f.receipt(last) != "cancelled" || f.receipt(c.ID) != "claimed" {
		t.Fatal("clear didn't cancel exactly waiting turns")
	}
	f.publish(f.resultBody(clear.Job, "cleared one waiting turn"), 200)
	next := f.requireJob(true, f.submit("command", "/next"), "command", "/next", 0)
	f.publish(f.resultBody(next, "nothing waiting"), 200)
	later := f.submit("command", "/continue")
	f.submit("command", "/stop")
	stop := f.pollV2(true)
	if stop.Job == nil || stop.Job.Text != "/stop" || stop.Cleared == nil || *stop.Cleared != 1 || f.receipt(later) != "cancelled" || f.receipt(c.ID) != "claimed" {
		t.Fatal("stop did not distinguish active and waiting continuations")
	}
	delete(p, "inline_keyboard")
	f.publish(p, 200)
	f.publish(f.resultBody(stop.Job, "stopped"), 200)
	f.submit("command", "/queue clear")
	if zero := f.pollV2(false); zero.Cleared == nil || *zero.Cleared != 0 || zero.QueueCount != 0 {
		t.Fatal("empty clear omitted zero")
	}
}

func TestAIControlsSessionBoundary(t *testing.T) {
	f := newControlFixture(t)
	path := f.root + "/interactions"
	prior := f.publish(f.resultBody(f.runControl("/status"), "Had no buttons"), 200)
	p := f.resultBody(f.runControl("/queue"), "Old controls")
	keyboard := aiKeyboard{{{Text: "Clear waiting", Command: "/queue clear"}, {Text: "Another turn", Prompt: "old follow-up"}}}
	p["inline_keyboard"] = keyboard
	f.publish(p, 200)
	old := f.history()[0].ReplyMarkup.Keyboard[0]
	j := f.runControl("/sessions active")
	p = f.resultBody(j, "Choose session")
	pick := "/pick " + testAIID(t)
	p["inline_keyboard"] = aiKeyboard{{{Text: "Choose B", Command: pick}}}
	f.publish(p, 200)
	click := f.input("action", f.history()[0].ReplyMarkup.Keyboard[0][0].Callback)
	id := f.submit("prompt", "A only")
	for _, cmd := range []string{"/new", "/disconnect", "/sessions 2"} {
		f.req("POST", path, f.owner.Token, f.input("command", cmd), 409)
	}
	f.req("POST", path, f.owner.Token, click, 409) // no consumption on rejection
	job := f.requireJob(false, id, "prompt", "A only", 0)
	f.req("POST", path, f.owner.Token, click, 409)
	f.publish(f.resultBody(job, "In A"), 200)
	f.req("POST", path, f.owner.Token, click, 201)
	for _, cmd := range []string{"/new", "/disconnect", "/sessions 3", "/continue", "/name accidental"} {
		f.req("POST", path, f.owner.Token, f.input("command", cmd), 409)
	}
	if f.pollV2(true).Job != nil {
		t.Fatal("dispatched boundary to busy worker")
	}
	job = f.requireJob(false, click["id"].(string), "command", pick, 0)
	f.req("POST", path, f.owner.Token, f.input("prompt", "during switch"), 409)
	f.publish(f.resultBody(job, "In B"), 200)
	for _, b := range old {
		f.req("POST", path, f.owner.Token, f.input("action", b.Callback), 409)
	}
	f.menu(prior, 0, keyboard, 409) // even a previously empty reply is from A
	if c := f.pollV2(false); c.Job != nil || c.QueueCount != 0 {
		t.Fatal("A's turns silently dispatched in B")
	}
}

func (f *aiFixture) viewPoll(version int, busy bool, want int, headers ...string) *httptest.ResponseRecorder {
	f.t.Helper()
	body, err := json.Marshal(map[string]any{"client_id": f.client, "busy": busy, "controls_version": version})
	if err != nil {
		f.t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/ai/claim", bytes.NewReader(body))
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Authorization", "Bearer "+f.token)
	for _, h := range headers {
		r.Header.Add("X-Ferry-AI-Views", h)
	}
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, r)
	assertStatus(f.t, w, want)
	return w
}

func TestAIViewTicketNegotiation(t *testing.T) {
	for _, version := range []int{1, 2} {
		f := newJobsFixture(t)
		for _, h := range [][]string{{""}, {"2"}, {"1, 1"}, {"1", "1"}} {
			f.viewPoll(version, false, 400, h...)
		}
		for _, offer := range []bool{true, false, true} { // activation and subsequent polls; no field without an offer
			var headers []string
			if offer {
				headers = []string{"1"}
			}
			if version == 1 && offer {
				f.viewPoll(1, false, 400, headers...)
				continue
			}
			var wire map[string]json.RawMessage
			decodeResponse(t, f.viewPoll(version, false, 200, headers...), &wire)
			if flag, exists := wire["view_tickets"]; exists != offer || (exists && string(flag) != "true") {
				t.Fatalf("v%d offer %t: view_tickets = %s (present=%t)", version, offer, flag, exists)
			}
		}
		f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": version, "view_tickets": true}, 400)
		if version == 1 {
			f.submit("command", "/status")
			p := f.resultBody(f.claim(false, 200), "Legacy status")
			p["inline_keyboard"] = aiKeyboard{{{Text: "Details", Command: "/view " + testAIID(t)}}}
			f.publish(p, 400)
		}
	}
}

func TestAIViewTicketBusyAndOneShot(t *testing.T) {
	f := newControlFixture(t)
	path := f.root + "/interactions"
	view := "/view " + testAIID(t)
	f.req("POST", path, f.owner.Token, f.input("command", view), 400)
	p := f.resultBody(f.runControl("/sessions active"), "Choose a page")
	for _, bad := range []string{"/view", "/view ABCD", "/view " + strings.Repeat("A", 32)} {
		p["inline_keyboard"] = aiKeyboard{{{Text: "Next page", Command: bad}}}
		f.publish(p, 400)
	}
	p["inline_keyboard"] = aiKeyboard{{{Text: "Next page", Command: view}}}
	f.publish(p, 200)
	handle := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	active := f.requireJob(false, f.submit("prompt", "active"), "prompt", "active", 0)
	p = f.resultBody(active, "Cannot mint native tickets")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Details", Command: view}}}
	f.publish(p, 400)
	waiting := f.submit("prompt", "waiting")
	for _, read := range []string{"/sessions", "/sessions active", "/sessions archived", "/sessions page 2"} {
		job := f.requireJob(true, f.submit("command", read), "command", read, 1)
		f.publish(f.resultBody(job, "Browsing"), 200)
	}
	f.req("POST", path, f.owner.Token, f.input("command", "/sessions 2"), 409)
	click := f.input("action", handle)
	f.req("POST", path, f.owner.Token, click, 201)
	f.req("POST", path, f.owner.Token, click, 200)
	f.req("POST", path, f.peer.Token, f.input("action", handle), 409)
	var claim aiClaimValue
	decodeResponse(t, f.viewPoll(2, true, 200, "1"), &claim)
	if !claim.ViewTickets || claim.QueueCount != 1 || claim.Job == nil || claim.Job.ID != click["id"] || claim.Job.Kind != "command" || claim.Job.Text != view {
		t.Fatal("registered view not claimed as a control alongside the active turn")
	}
	f.publish(f.resultBody(claim.Job, "Page two"), 200)
	if f.receipt(active.ID) != "claimed" || f.receipt(waiting) != "queued" {
		t.Fatal("inspecting a page disturbed work")
	}
}

func TestAIControlsBoundaryQueueInspection(t *testing.T) {
	f := newControlFixture(t)
	path := f.root + "/interactions"
	p := f.resultBody(f.runControl("/status"), "Choices")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Queue", Command: "/queue"}, {Text: "Literal", Prompt: "/queue"},
		{Text: "Apply", Command: "/pick " + testAIID(t)}, {Text: "Browse", Command: "/view " + testAIID(t)}}}
	f.publish(p, 200)
	buttons := f.history()[0].ReplyMarkup.Keyboard[0]
	boundary := f.submit("command", "/disconnect")
	for _, cmd := range []string{"/sessions", "/sessions active", "/status", "/stop", "/new", "/queue clear"} {
		r := f.req("POST", path, f.owner.Token, f.input("command", cmd), 409)
		if !strings.Contains(r.Body.String(), "ai_session_busy") || !strings.Contains(r.Body.String(), "/queue") {
			t.Fatal("no actionable pending-boundary error", r.Body.String())
		}
	}
	for _, b := range buttons[1:] { // not even a registered /view or a literal /queue is a queue inspection
		f.req("POST", path, f.peer.Token, f.input("action", b.Callback), 409)
	}
	f.req("POST", path, f.owner.Token, f.input("prompt", "/queue"), 409)
	id := f.submit("action", buttons[0].Callback)
	later := f.submit("command", "/queue")
	var c aiClaimValue
	decodeResponse(t, f.viewPoll(2, true, 200, "1"), &c)
	if c.Job == nil || c.Job.ID != id || c.Queue == nil || !c.ViewTickets || !c.Queue.SessionChangePending || c.QueueCount != 0 || c.Queue.Total != 0 {
		t.Fatal("busy poll hid the pending change, or counted it as a turn", c)
	}
	if f.pollV2(false).Job != nil {
		t.Fatal("boundary overtook a claimed inspection")
	}
	inspectionReply := f.publish(f.resultBody(c.Job, "Change pending"), 200)
	legacy := f.viewPoll(2, true, 200) // same /queue admission for non-offering V2 workers; no new wire fields
	if strings.Contains(legacy.Body.String(), "session_change_pending") || strings.Contains(legacy.Body.String(), "view_tickets") {
		t.Fatal("unexpected fields for older V2")
	}
	var plain aiClaimValue
	decodeResponse(t, legacy, &plain)
	if plain.Job == nil || plain.Job.ID != later || plain.Queue == nil {
		t.Fatal("missing legacy inspection")
	}
	// An admitted Refresh on this inspection is still a read. The change
	// must invalidate its old menu, not cancel the already-spent callback.
	refresh := queueCell(t, f, plain, "/queue")
	later = f.submit("action", refresh)
	job := f.requireJob(false, boundary, "command", "/disconnect", 0) // newer /queue cannot starve the change
	behind := f.submit("command", "/queue")                           // admission while the boundary is claimed is also read-only
	f.req("POST", path, f.owner.Token, f.input("command", "/queue clear"), 409)
	if f.pollV2(false).Job != nil || f.pollV2(true).Job != nil {
		t.Fatal("overlapped a claimed boundary")
	}
	f.publish(f.resultBody(job, "Changed"), 200)
	// This inspection was admitted after the boundary but ran before it. Its
	// reply (even without initial buttons) must not grant old-context menus.
	var inspectionEdit int64
	if err := f.store.db.QueryRow(`SELECT coalesce((SELECT sequence FROM message_edits WHERE message_id=?),0)`, inspectionReply).Scan(&inspectionEdit); err != nil {
		t.Fatal(err)
	}
	f.menu(inspectionReply, inspectionEdit, aiKeyboard{{{Text: "Old context", Command: "/new"}}}, 409)
	for _, id := range []string{later, behind} {
		var settled aiClaimValue
		w := f.viewPoll(2, true, 200, "1")
		decodeResponse(t, w, &settled)
		if settled.Job == nil || settled.Job.ID != id || settled.Queue == nil || strings.Contains(w.Body.String(), "session_change_pending") {
			t.Fatal("missing inspection or reported a settled change")
		}
		f.publish(f.resultBody(settled.Job, "No pending change"), 200)
	}
}

func TestAIBoundaryRejectsRegisteredQueueVerbs(t *testing.T) {
	f := newControlFixture(t)
	for range aiQueuePageSize + 1 {
		f.submit("prompt", "Waiting")
	}
	list := queueOpen(t, f)
	page := queueCell(t, f, list, "/queue page 2")
	detail := queueInspect(t, f, "Waiting")
	skip := queueCell(t, f, detail, itemCmd("skip", detail.Queue.Items[0]))
	f.publish(f.resultBody(f.runControl("/queue clear"), "Settled"), 200)
	id := f.submit("command", "/new")
	for _, cb := range []string{page, skip} {
		f.req("POST", f.root+"/interactions", f.peer.Token, f.input("action", cb), 409)
	}
	if f.pollV2(true).Job != nil || f.receipt(id) != "queued" {
		t.Fatal("a queue subcommand was admitted during a pending change")
	}
}

func TestAIControlsBoundaryRefusalReasons(t *testing.T) {
	f := newControlFixture(t)
	refusal := func(reason string) {
		t.Helper()
		r := f.req("POST", f.root+"/interactions", f.owner.Token, f.input("command", "/new"), 409)
		if !strings.Contains(r.Body.String(), "ai_session_busy") || !strings.Contains(r.Body.String(), reason) {
			t.Fatal("wrong boundary refusal", r.Body.String())
		}
	}
	id := f.submit("prompt", "waiting")
	refusal("waiting turns")
	job := f.requireJob(false, id, "prompt", "waiting", 0)
	refusal("finish")
	f.publish(f.resultBody(job, "Done"), 200)
	id = f.submit("command", "/sessions")
	refusal("finish")
	job = f.requireJob(true, id, "command", "/sessions", 0)
	refusal("finish")
	f.publish(f.resultBody(job, "Categories"), 200)
}

func TestAIControlsAdditiveMigration(t *testing.T) {
	db, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	tx, err := db.BeginTx(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	// aiJobsSchema is the shipped, pre-controls schema. Only dependencies of
	// its trigger definitions are needed here (no generation/recall actions).
	_, err = tx.Exec(`CREATE TABLE ai_binding(generation TEXT); CREATE TABLE devices(id TEXT); CREATE TABLE messages(id TEXT); CREATE TABLE message_edits(message_id TEXT); CREATE TABLE retractions(message_id TEXT);` + aiJobsSchema + `
	 INSERT INTO ai_clients VALUES('old','generation',0);
	 INSERT INTO ai_choices VALUES('id','message','label','/stop');
	 INSERT INTO ai_jobs(id,timeline,generation,owner,admission,kind,state,source) VALUES('cmd','t','generation','owner',x'00','command','completed','x'),('p','t','generation','owner',x'01','action','completed','y');`)
	if err != nil {
		t.Fatal(err)
	}
	for range 2 {
		if err := migrateAIControls(t.Context(), tx); err != nil {
			t.Fatal(err)
		}
	}
	var ok bool
	err = tx.QueryRow(`SELECT EXISTS(SELECT 1 FROM ai_clients WHERE client='old' AND controls_version=1 AND heartbeat=0)
	 AND EXISTS(SELECT 1 FROM ai_choices WHERE kind='action' AND prompt='/stop')
	 AND EXISTS(SELECT 1 FROM ai_jobs WHERE id='cmd' AND kind='command' AND lane='control' AND state='completed' AND admission=x'00')
	 AND EXISTS(SELECT 1 FROM ai_jobs WHERE id='p' AND kind='action' AND lane='turn' AND state='completed' AND admission=x'01')`).Scan(&ok)
	if err != nil || !ok {
		t.Fatalf("migration changed legacy authority, receipts or activation: %v", err)
	}
}
