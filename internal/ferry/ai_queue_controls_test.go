package ferry

import (
	"encoding/json"
	"fmt"
	"strings"
	"testing"
)

// HTTP and SQLite only; all actors, rooms, prompts and credentials are fixtures.
func queueOpen(t *testing.T, f *aiFixture) aiClaimValue {
	t.Helper()
	return queuePoll(t, f, f.submit("command", "/queue"))
}
func queuePoll(t *testing.T, f *aiFixture, id string) aiClaimValue {
	t.Helper()
	c := f.pollV2(true)
	if c.Job == nil || c.Job.ID != id || c.Job.Text != "/queue" || c.Job.Kind != "command" || c.Queue == nil {
		t.Fatalf("not a queue collector: %+v", c)
	}
	return c
}
func queueCell(t *testing.T, f *aiFixture, c aiClaimValue, command string) string {
	t.Helper()
	p := f.resultBody(c.Job, "Fixture menu")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Queue option", Command: command}}}
	f.publish(p, 200)
	return f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
}
func queueClick(t *testing.T, f *aiFixture, c aiClaimValue, command string) aiClaimValue {
	t.Helper()
	return queuePoll(t, f, f.submit("action", queueCell(t, f, c, command)))
}
func itemCmd(verb string, it aiQueueItem) string {
	return fmt.Sprintf("/queue %s %s %d", verb, it.Source, it.Version)
}
func queueItem(t *testing.T, c aiClaimValue, label string) aiQueueItem {
	t.Helper()
	for _, it := range c.Queue.Items {
		if it.Label == label {
			return it
		}
	}
	t.Fatal("no shared label", label, c.Queue)
	return aiQueueItem{}
}
func queueInspect(t *testing.T, f *aiFixture, label string) aiClaimValue {
	t.Helper()
	c := queueOpen(t, f)
	it := queueItem(t, c, label)
	c = queueClick(t, f, c, itemCmd("show", it))
	if c.Queue.Selected != it.Source || len(c.Queue.Items) != 1 || queueItem(t, c, label) != it {
		t.Fatal("detail retargeted or included unrelated work", c.Queue)
	}
	return c
}
func queueSet(t *testing.T, f *aiFixture, c aiClaimValue, verb string) aiClaimValue {
	t.Helper()
	before := c.Queue.Items[0]
	cmd := itemCmd(verb, before)
	c = queueClick(t, f, c, cmd)
	after := queueItem(t, c, before.Label)
	if after.Source != before.Source || after.Version != before.Version+1 || c.Queue.Selected != before.Source {
		t.Fatal("missing CAS", c.Queue)
	}
	var applied string
	if err := f.store.db.QueryRow(`SELECT q_effect FROM ai_jobs WHERE id=?`, c.Job.ID).Scan(&applied); err != nil || applied != cmd {
		t.Fatal("unjournalled queue action", err)
	}
	return c
}

func TestAIQueueSharedSourcesAndCollectorGrants(t *testing.T) {
	f := newControlFixture(t)
	p := f.resultBody(f.requireJob(false, f.submit("prompt", "fixture question"), "prompt", "fixture question", 0), "Choose an answer")
	private := `{"question":"fixture question", "answer":"value never used as a label"}`
	p["inline_keyboard"] = aiKeyboard{{{Text: "Shared answer label", Prompt: private}}}
	f.publish(p, 200)
	cb := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	active := f.requireJob(false, f.submit("prompt", "active (not waiting)"), "prompt", "active (not waiting)", 0)
	answer := f.submit("action", cb)
	cont := f.submit("command", "/continue")
	status := f.submit("command", "/status")
	c := f.pollV2(true)
	if c.Job.ID != status || c.Queue != nil {
		t.Fatal("ordinary command collected waiting sources")
	}
	f.publish(f.resultBody(c.Job, "Status"), 200)
	if poll := f.pollV2(true); poll.Job != nil || poll.Queue != nil {
		t.Fatal("heartbeat disclosed queue")
	}
	c = queueOpen(t, f)
	it := queueItem(t, c, "Shared answer label")
	contin := queueItem(t, c, "/continue")
	b, _ := json.Marshal(c)
	if c.QueueCount != 2 || c.Queue.Total != 2 || it.Position != 1 || !contin.Continuation || strings.Contains(string(b), "value never used") || strings.Contains(string(b), "active (not waiting)") {
		t.Fatal("bad projection", string(b))
	}
	// Neither a typed hidden verb, a list offered as an edit grant, nor an
	// off-page/foreign guessed source ID is an item-edit capability.
	p = f.resultBody(c.Job, "Untrusted projection")
	for _, bad := range []string{itemCmd("priority", it), "/queue show " + testAIID(t) + " 0", "/queue show " + it.Source + " 1", "/queue page 4", itemCmd("steer", it)} {
		p["inline_keyboard"] = aiKeyboard{{{Text: "No", Command: bad}}}
		f.publish(p, 400)
		f.req("POST", f.root+"/interactions", f.owner.Token, f.input("command", bad), 400)
	}
	c = queueClick(t, f, c, itemCmd("show", contin))
	p = f.resultBody(c.Job, "Detail")
	for _, bad := range []string{itemCmd("priority", contin), itemCmd("normal", contin), itemCmd("skip", it), itemCmd("show", it)} {
		p["inline_keyboard"] = aiKeyboard{{{Text: "Wrong selection", Command: bad}}}
		f.publish(p, 400)
	}
	delete(p, "inline_keyboard")
	f.publish(p, 200)
	c = queueInspect(t, f, "Shared answer label")
	c = queueSet(t, f, c, "skip")
	c = queueSet(t, f, c, "keep")
	f.publish(f.resultBody(c.Job, "Kept"), 200)
	f.publish(f.resultBody(active, "Done"), 200)
	f.publish(f.resultBody(f.requireJob(false, answer, "action", private, 1), "Original question value preserved"), 200)
	f.publish(f.resultBody(f.requireJob(false, cont, "command", "/continue", 0), "Done"), 200)
}

func TestAIQueueCASPriorityAndSkipAtDispatch(t *testing.T) {
	f := newControlFixture(t)
	ids := map[string]string{}
	for _, label := range []string{"first", "second", "third", "fourth"} {
		ids[label] = f.submit("prompt", label)
	}
	// Two different, live item submenus on the same revision can both be
	// consumed before polling resumes. Only the first claim may mutate it.
	first := queueInspect(t, f, "fourth")
	it := first.Queue.Items[0]
	priority := queueCell(t, f, first, itemCmd("priority", it))
	second := queueInspect(t, f, "fourth")
	skip := queueCell(t, f, second, itemCmd("skip", it))
	one := f.input("action", priority)
	two := f.input("action", skip)
	path := f.root + "/interactions"
	f.req("POST", path, f.owner.Token, one, 201)
	f.req("POST", path, f.owner.Token, two, 201)
	c := queuePoll(t, f, one["id"].(string))
	it = c.Queue.Items[0]
	if !it.Priority || it.Skipped || it.Version != 1 || it.Position != 1 {
		t.Fatal(it)
	}
	f.publish(f.resultBody(c.Job, "Priority"), 200)
	f.req("POST", path, f.owner.Token, one, 200)
	f.req("POST", path, f.owner.Token, f.input("action", priority), 409)
	c = queuePoll(t, f, two["id"].(string))
	if !c.Queue.Stale || len(c.Queue.Items) != 0 {
		t.Fatal("stale skip had authority")
	}
	f.publish(f.resultBody(c.Job, "Stale"), 200)
	c = queueInspect(t, f, "second")
	c = queueSet(t, f, c, "priority")
	if c.Queue.Items[0].Position != 1 {
		t.Fatal("priority tie did not use FIFO")
	}
	f.publish(f.resultBody(c.Job, "Done"), 200)
	c = queueInspect(t, f, "third")
	c = queueSet(t, f, c, "priority")
	c = queueSet(t, f, c, "normal")
	c = queueSet(t, f, c, "skip")
	f.publish(f.resultBody(c.Job, "Skipped at dispatch"), 200)
	for _, label := range []string{"second", "fourth", "first"} {
		c = f.pollV2(false)
		if c.Job == nil || c.Job.ID != ids[label] || c.Queue != nil {
			t.Fatal("bad dispatch order", c.Job)
		}
		f.publish(f.resultBody(c.Job, "Done"), 200)
	}
	f.submit("command", "/next")
	c = f.pollV2(true)
	if c.Ready == nil || *c.Ready != 0 || c.Queue != nil || c.QueueCount != 1 || f.receipt(ids["third"]) != "queued" {
		t.Fatal("skip counted as executable, or was discarded while busy")
	}
	f.publish(f.resultBody(c.Job, "Nothing executable"), 200)
	if c = f.pollV2(false); c.Job != nil || c.QueueCount != 0 || f.receipt(ids["third"]) != "cancelled" {
		t.Fatal("skipped head dispatched")
	}
}

func TestAIQueuePagingAndRevocation(t *testing.T) {
	f := newControlFixture(t)
	for i := 1; i <= 16; i++ {
		f.submit("prompt", fmt.Sprintf("queued-%02d", i))
	}
	f.req("POST", f.root+"/interactions", f.peer.Token, f.input("command", "/continue"), 429)
	c := queueOpen(t, f)
	for page := 1; page <= 4; page++ {
		if c.Queue.Total != 16 || c.Queue.Page != page || len(c.Queue.Items) != 4 {
			t.Fatal("unbounded or incomplete page", c.Queue)
		}
		for i, it := range c.Queue.Items {
			pos := (page-1)*4 + i + 1
			if it.Position != pos || it.Label != fmt.Sprintf("queued-%02d", pos) {
				t.Fatal("bad ordinal", it)
			}
		}
		if page < 4 {
			c = queueClick(t, f, c, fmt.Sprintf("/queue page %d", page+1))
		}
	}
	// Recall after collection but before publication. Withhold an old shared
	// label even from the result text; retry must use the original result hash.
	it := c.Queue.Items[0]
	f.req("DELETE", f.root+"/messages/"+it.Source, f.peer.Token, nil, 200)
	p := f.resultBody(c.Job, "Inspect "+it.Label)
	p["inline_keyboard"] = aiKeyboard{{{Text: it.Label, Command: itemCmd("show", it)}}}
	id := f.publish(p, 200)
	if id != f.publish(p, 200) || f.history()[0].ReplyMarkup != nil || strings.Contains(*f.history()[0].Text, it.Label) {
		t.Fatal("recalled source republished")
	}
	// Grant survives neither waiting receipt cancellation nor selection/activation boundaries.
	c = queueInspect(t, f, "queued-01")
	old := queueCell(t, f, c, itemCmd("skip", c.Queue.Items[0]))
	f.submit("command", "/queue clear")
	c = f.pollV2(true)
	if c.Queue != nil || c.Cleared == nil || *c.Cleared != 15 {
		t.Fatal("clear did not use existing queue")
	}
	f.publish(f.resultBody(c.Job, "Cleared"), 200)
	f.publish(f.resultBody(f.runControl("/disconnect"), "Detached"), 200)
	f.submit("prompt", "queued-01")
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("action", old), 409)
	c = f.pollV2(false)
	if c.Job == nil || c.Job.Text != "queued-01" {
		t.Fatal("old menu affected new session")
	}
}

func TestAIQueueNoStaleAggregateControls(t *testing.T) {
	f := newControlFixture(t)
	f.submit("prompt", "waiting")
	c := queueOpen(t, f)
	p := f.resultBody(c.Job, "Legacy aggregate menu")
	p["inline_keyboard"] = aiKeyboard{{{Text: "Clear", Command: "/queue clear"}}, {{Text: "Next", Command: "/next"}, {Text: "Inspect", Command: itemCmd("show", c.Queue.Items[0])}}, {{Text: "Literal question value", Prompt: "/queue clear"}}}
	reply := f.publish(p, 200)
	if f.publish(p, 200) != reply {
		t.Fatal("changed publication digest")
	}
	keys := f.history()[0].ReplyMarkup.Keyboard
	if len(keys) != 2 || len(keys[0]) != 1 || keys[0][0].Text != "Inspect" || keys[1][0].Text != "Literal question value" {
		t.Fatal("aggregate grant exposed or literal value altered", keys)
	}
}

func TestAIQueueActivationAndOnePublication(t *testing.T) {
	f := newControlFixture(t)
	turn := f.submit("prompt", "queued under the first activation")
	c := queueInspect(t, f, "queued under the first activation")
	cmd := itemCmd("skip", c.Queue.Items[0])
	handle := queueCell(t, f, c, cmd)
	reply := f.history()[0]
	// The CAS menu-replacement port is not a second publisher of queue grants.
	// A refused replacement rolls back its edit and leaves the original intact.
	body, _ := json.Marshal(map[string]any{"client_id": f.client, "generation": f.settings.Revision, "message_id": reply.ID, "expected_edit_sequence": reply.EditSequence, "inline_keyboard": aiKeyboard{{{Text: "reissued", Command: cmd}}}})
	w := authenticatedRequest(t, f.h, "POST", "/api/v1/ai/menu", string(body), f.token)
	if w.Code < 400 || f.history()[0].ReplyMarkup.Keyboard[0][0].Callback != handle {
		t.Fatal("replacement reissued queue grant")
	}
	c = queuePoll(t, f, f.submit("action", handle))
	if !c.Queue.Items[0].Skipped {
		t.Fatal("missing CAS before lost acknowledgement")
	}
	late := f.resultBody(c.Job, "Stale worker")
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
		t.Fatal(err)
	}
	f.client = testAIID(t)
	activation := f.pollV2(false)
	if activation.Job != nil || activation.Queue != nil || f.receipt(turn) != "cancelled" || f.receipt(c.Job.ID) != "unknown" {
		t.Fatal("activation inherited lost queue authority")
	}
	f.publish(late, 409)
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("action", handle), 409)
	if next := f.pollV2(false); next.Job != nil {
		t.Fatal("replayed work")
	}

	old := newJobsFixture(t)
	old.start()
	old.submit("prompt", "legacy waiting")
	old.submit("command", "/queue")
	legacy := old.poll(true, 200)
	if legacy.Job == nil || legacy.Job.Text != "/queue" || legacy.Queue != nil || legacy.QueueCount != 1 {
		t.Fatal("v1 projection changed")
	}
}

func TestAIQueueCollectorScopes(t *testing.T) {
	f := newJobsFixture(t)
	c := f.pollV2(false)
	if c.Queue != nil || c.Job != nil {
		t.Fatal("activation collected items")
	}
	f.submit("prompt", "waiting")
	c = queueOpen(t, f)
	it := c.Queue.Items[0]
	f.publish(f.resultBody(c.Job, "List"), 200)
	for _, cmd := range []string{"/status", "/abort", "/queue clear", "/stop"} {
		f.submit("command", cmd)
		c = f.pollV2(true)
		if c.Job.Text != cmd || c.Queue != nil {
			t.Fatal("collector scope widened", cmd)
		}
		p := f.resultBody(c.Job, "Not a collector")
		p["inline_keyboard"] = aiKeyboard{{{Text: "Guessed", Command: itemCmd("show", it)}}}
		f.publish(p, 400)
		delete(p, "inline_keyboard")
		f.publish(p, 200)
	}
	// Even if the binding owner remains authorized, an edited collector source
	// between click admission and claim no longer grants mutation.
	f.submit("prompt", "another")
	c = queueInspect(t, f, "another")
	it = c.Queue.Items[0]
	cb := queueCell(t, f, c, itemCmd("skip", it))
	q := f.submit("action", cb)
	var source string
	if err := f.store.db.QueryRow(`SELECT source FROM ai_jobs WHERE id=?`, c.Job.ID).Scan(&source); err != nil {
		t.Fatal(err)
	}
	f.req("PUT", f.root+"/messages/"+source+"/text", f.peer.Token, map[string]any{"text": "Changed", "expected_edit_sequence": 0}, 200)
	c = queuePoll(t, f, q)
	if !c.Queue.Stale {
		t.Fatal("revoked collector remained authoritative")
	}
	f.publish(f.resultBody(c.Job, "Stale"), 200)
	if c = f.pollV2(false); c.Job.Text != "another" {
		t.Fatal("revoked skip took effect")
	}
}
