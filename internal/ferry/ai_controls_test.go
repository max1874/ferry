package ferry

import (
	"database/sql"
	"encoding/json"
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
