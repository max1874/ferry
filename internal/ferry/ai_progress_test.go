package ferry

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type progressClock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *progressClock) now() time.Time { c.mu.Lock(); defer c.mu.Unlock(); return c.t }
func (c *progressClock) advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

// The hub belongs to one handler. Swap in a handler with an injected clock and
// long-poll duration after the HTTP-only setup; all durable state is shared.
func newProgressFixture(t *testing.T, wait time.Duration) (*aiFixture, *progressClock) {
	t.Helper()
	f := newJobsFixture(t)
	c := &progressClock{t: time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)}
	f.h = newHandler(f.store, HandlerOptions{Logger: log.New(io.Discard, "", 0), progressWait: wait}, c.now)
	return f, c
}

var (
	progressThinking = map[string]any{"type": "thinking", "text": "Considering the files"}
	progressRunning  = map[string]any{"type": "tool", "name": "bash", "input": "ls -la", "status": "running"}
	progressDone     = map[string]any{"type": "tool", "name": "bash", "input": "ls", "output": "a\nb", "status": "done"}
	progressText     = map[string]any{"type": "text", "text": "Partial **answer**"}
)

func (f *aiFixture) progressBody(job *aiJob, sequence int64, blocks ...map[string]any) map[string]any {
	f.t.Helper()
	if job == nil {
		f.t.Fatal("expected a claim")
	}
	if blocks == nil {
		blocks = []map[string]any{}
	}
	return map[string]any{"client_id": f.client, "generation": f.settings.Revision, "id": job.ID, "lease": job.Lease, "sequence": sequence, "blocks": blocks}
}

func (f *aiFixture) progress(body map[string]any, status int) int64 {
	f.t.Helper()
	r := f.req("POST", "/api/v1/ai/progress", f.token, body, status)
	var v struct {
		Sequence int64 `json:"sequence"`
	}
	if status == 200 {
		decodeResponse(f.t, r, &v)
	}
	return v.Sequence
}

func (f *aiFixture) watch(token, query string, status int) (aiProgressView, string) {
	f.t.Helper()
	r := f.req("GET", f.root+"/ai/progress"+query, token, nil, status)
	var v aiProgressView
	if status == 200 {
		decodeResponse(f.t, r, &v)
		if !validID(v.Epoch) || v.Turns == nil {
			f.t.Fatalf("malformed progress view: %s", r.Body.String())
		}
	}
	return v, r.Body.String()
}

func cursor(v aiProgressView) string { return fmt.Sprintf("?epoch=%s&after=%d", v.Epoch, v.Revision) }

func TestAIProgressRoundTrip(t *testing.T) {
	f, clock := newProgressFixture(t, time.Second)
	f.start()
	empty, _ := f.watch(f.owner.Token, "", 200)
	if empty.Revision != 0 || len(empty.Turns) != 0 {
		t.Fatalf("progress before any turn: %+v", empty)
	}
	f.submit("prompt", "hello")
	job := f.claim(false, 200)
	source := f.history()[0]
	if f.progress(f.progressBody(job, 1, progressThinking, progressRunning), 200) != 1 {
		t.Fatal("first snapshot not stored")
	}
	v, raw := f.watch(f.peer.Token, "", 200)
	if v.Epoch != empty.Epoch || v.Revision <= empty.Revision || len(v.Turns) != 1 {
		t.Fatalf("unexpected view: %s", raw)
	}
	turn := v.Turns[0]
	if turn.Source != source.ID || turn.State != "working" || turn.Message != "" || turn.Sequence != 1 || len(turn.Blocks) != 2 ||
		turn.Blocks[0].Type != "thinking" || *turn.Blocks[0].Text != "Considering the files" || turn.Blocks[1].Name == nil || *turn.Blocks[1].Input != "ls -la" ||
		turn.Blocks[1].Output != nil || turn.Blocks[1].Status != "running" {
		t.Fatalf("unexpected working turn: %s", raw)
	}
	for _, secret := range []string{job.ID, job.Lease, f.client, f.owner.Device.ID, f.peer.Device.ID, f.token} {
		if strings.Contains(raw, secret) {
			t.Fatal("progress view exposed a job, lease, client, owner or credential")
		}
	}
	assertJSONKeys(t, []byte(raw), "progress view", []string{"epoch", "revision", "turns"})

	// Sequence is monotonic; an older or equal snapshot keeps the stored one.
	if f.progress(f.progressBody(job, 3, progressThinking, progressDone, progressText), 200) != 3 ||
		f.progress(f.progressBody(job, 2, progressThinking), 200) != 3 || f.progress(f.progressBody(job, 3), 200) != 3 {
		t.Fatal("sequence not monotonic")
	}
	v, raw = f.watch(f.owner.Token, "", 200)
	if len(v.Turns) != 1 || v.Turns[0].Sequence != 3 || len(v.Turns[0].Blocks) != 3 || *v.Turns[0].Blocks[1].Output != "a\nb" {
		t.Fatalf("stale snapshot replaced a newer one: %s", raw)
	}

	// Progress neither renews the heartbeat nor changes the job.
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-10 WHERE client=?`, f.client); err != nil {
		t.Fatal(err)
	}
	var before, after int64
	if err := f.store.db.QueryRow(`SELECT heartbeat FROM ai_clients WHERE client=?`, f.client).Scan(&before); err != nil {
		t.Fatal(err)
	}
	marker := "transient-progress-marker-" + testAIID(t)
	f.progress(f.progressBody(job, 4, map[string]any{"type": "text", "text": marker}), 200)
	if err := f.store.db.QueryRow(`SELECT heartbeat FROM ai_clients WHERE client=?`, f.client).Scan(&after); err != nil || after != before {
		t.Fatal("progress renewed the heartbeat", err)
	}
	if f.receipt(job.ID) != "claimed" {
		t.Fatal("progress changed the job state")
	}
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch() WHERE client=?`, f.client); err != nil {
		t.Fatal(err)
	}
	// Memory only: not in history, search, export or any database file.
	for _, suffix := range []string{"/messages", "/messages?history=timeline", "/search?q=" + marker, "/export"} {
		if strings.Contains(f.req("GET", f.root+suffix, f.owner.Token, nil, 200).Body.String(), marker) {
			t.Fatal("progress leaked into", suffix)
		}
	}
	if _, err := f.store.db.Exec(`PRAGMA wal_checkpoint(FULL)`); err != nil {
		t.Fatal(err)
	}
	files, _ := filepath.Glob(filepath.Join(filepath.Dir(f.store.blobsDir), "ferry.db*"))
	if len(files) == 0 {
		t.Fatal("database files not found")
	}
	for _, name := range files {
		raw, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		if strings.Contains(string(raw), marker) {
			t.Fatal("progress was persisted in", name)
		}
	}

	working, _ := f.watch(f.owner.Token, "", 200)
	reply := f.publish(f.resultBody(job, "Final answer"), 200)
	v, raw = f.watch(f.owner.Token, "", 200)
	if v.Revision <= working.Revision || len(v.Turns) != 1 || v.Turns[0].State != "completed" || v.Turns[0].Message != reply ||
		v.Turns[0].Source != source.ID || v.Turns[0].Sequence != 4 {
		t.Fatalf("publication did not complete the turn: %s", raw)
	}
	// Once published the job is not claimed: a late snapshot is stale, never a draft.
	f.progress(f.progressBody(job, 5, progressText), 409)
	clock.advance(aiProgressRetention - time.Second)
	if v, _ = f.watch(f.owner.Token, "", 200); len(v.Turns) != 1 || v.Turns[0].State != "completed" {
		t.Fatal("completed turn expired early")
	}
	clock.advance(2 * time.Second)
	if v, _ = f.watch(f.owner.Token, "", 200); len(v.Turns) != 0 {
		t.Fatal("completed turn outlived its retention")
	}
}

func progressPost(f *aiFixture, raw string, want int) {
	f.t.Helper()
	assertStatus(f.t, authenticatedRequest(f.t, f.h, "POST", "/api/v1/ai/progress", raw, f.token), want)
}

func TestAIProgressStrictDecodingAndLimits(t *testing.T) {
	f, _ := newProgressFixture(t, time.Second)
	f.start()
	f.submit("prompt", "hello")
	job := f.claim(false, 200)
	head := fmt.Sprintf(`{"client_id":%q,"generation":%q,"id":%q,"lease":%q`, f.client, f.settings.Revision, job.ID, job.Lease)
	with := func(tail string) string { return head + tail + "}" }
	block := func(b string) string { return with(`,"sequence":1,"blocks":[` + b + `]`) }
	progressPost(f, block(`{"type":"tool","name":"bash","input":"","output":"","status":"error"},{"type":"text","text":""}`), 200)
	big := strings.Repeat("a", aiProgressMaxField)
	for name, raw := range map[string]string{
		"missing blocks":       with(`,"sequence":2`),
		"null blocks":          with(`,"sequence":2,"blocks":null`),
		"extra field":          with(`,"sequence":2,"blocks":[],"busy":false`),
		"duplicate field":      with(`,"sequence":2,"sequence":3,"blocks":[]`),
		"escaped duplicate":    with(`,"sequence":2,"sequ\u0065nce":3,"blocks":[]`),
		"zero sequence":        with(`,"sequence":0,"blocks":[]`),
		"negative sequence":    with(`,"sequence":-1,"blocks":[]`),
		"fractional sequence":  with(`,"sequence":1.5,"blocks":[]`),
		"unsafe sequence":      with(`,"sequence":9007199254740992,"blocks":[]`),
		"string sequence":      with(`,"sequence":"2","blocks":[]`),
		"null block":           block(`null`),
		"unknown type":         block(`{"type":"image","text":"x"}`),
		"type case":            block(`{"type":"Text","text":"x"}`),
		"missing type":         block(`{"text":"x"}`),
		"thinking with status": block(`{"type":"thinking","text":"x","status":"done"}`),
		"text without text":    block(`{"type":"text"}`),
		"null text":            block(`{"type":"text","text":null}`),
		"duplicate block key":  block(`{"type":"text","text":"x","text":"y"}`),
		"tool without status":  block(`{"type":"tool","name":"bash","input":"ls"}`),
		"tool with text":       block(`{"type":"tool","name":"bash","input":"ls","status":"done","text":"x"}`),
		"unknown status":       block(`{"type":"tool","name":"bash","input":"ls","status":"queued"}`),
		"empty name":           block(`{"type":"tool","name":"","input":"ls","status":"done"}`),
		"control in name":      block(`{"type":"tool","name":"ba\nsh","input":"ls","status":"done"}`),
		"long name":            block(fmt.Sprintf(`{"type":"tool","name":%q,"input":"","status":"done"}`, strings.Repeat("n", aiProgressMaxName+1))),
		"lone surrogate":       block(`{"type":"text","text":"\ud800"}`),
		"long text":            block(fmt.Sprintf(`{"type":"text","text":%q}`, big+"a")),
		"long output":          block(fmt.Sprintf(`{"type":"tool","name":"bash","input":"","output":%q,"status":"done"}`, big+"a")),
		"credential in output": block(fmt.Sprintf(`{"type":"tool","name":"bash","input":"env","output":"TOKEN=%s","status":"done"}`, f.token)),
		"credential in name":   block(fmt.Sprintf(`{"type":"tool","name":%q,"input":"","status":"done"}`, f.token)),
		"too many blocks":      block(strings.TrimSuffix(strings.Repeat(`{"type":"text","text":""},`, aiProgressMaxBlocks+1), ",")),
		"too many bytes":       block(strings.TrimSuffix(strings.Repeat(fmt.Sprintf(`{"type":"text","text":%q},`, big), aiProgressMaxStrings/aiProgressMaxField+1), ",")),
		"bad client":           fmt.Sprintf(`{"client_id":"x","generation":%q,"id":%q,"lease":%q,"sequence":2,"blocks":[]}`, f.settings.Revision, job.ID, job.Lease),
	} {
		t.Run(name, func(t *testing.T) { progressPost(f, raw, 400) })
	}
	// Exactly at the limits is accepted.
	progressPost(f, with(`,"sequence":9007199254740991,"blocks":[`+strings.TrimSuffix(strings.Repeat(fmt.Sprintf(`{"type":"text","text":%q},`, big), aiProgressMaxStrings/aiProgressMaxField), ",")+`]`), 200)
	progressPost(f, block(fmt.Sprintf(`{"type":"tool","name":%q,"input":"","status":"done"}`, strings.Repeat("é", aiProgressMaxName/2))), 200)
	progressPost(f, with(`,"sequence":2,"blocks":[],"pad":"`+strings.Repeat("x", maxJSONBody)+`"`), 413)
	r := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/ai/progress", strings.NewReader(block(`{"type":"text","text":"x"}`)))
	r.Header.Set("Content-Type", "text/plain")
	r.Header.Set("Authorization", "Bearer "+f.token)
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, r)
	assertStatus(t, w, 415)
}

func TestAIProgressConnectorAuthority(t *testing.T) {
	f, _ := newProgressFixture(t, time.Second)
	f.start()
	f.submit("prompt", "active")
	job := f.claim(false, 200)
	queued := f.submit("prompt", "waiting")
	good := f.progressBody(job, 1, progressText)
	stale := func(change func(map[string]any)) {
		t.Helper()
		body := f.progressBody(job, 1, progressText)
		change(body)
		f.progress(body, 409)
	}
	stale(func(b map[string]any) { b["lease"] = testAIID(t) })
	stale(func(b map[string]any) { b["client_id"] = testAIID(t) })
	stale(func(b map[string]any) { b["generation"] = testAIID(t) })
	stale(func(b map[string]any) { b["id"] = testAIID(t) })
	stale(func(b map[string]any) { b["id"] = queued })
	// Neither a device bearer nor an API token may publish progress.
	f.req("POST", "/api/v1/ai/progress", f.owner.Token, good, 403)
	var content issuedIntegration
	decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]string{"name": "content", "scope": "read_write"}, 201), &content)
	f.req("POST", "/api/v1/ai/progress", content.Token, good, 403)
	f.progress(good, 200)

	// Only the turn lane: a claimed control command is not eligible.
	f.publish(f.resultBody(job, "done"), 200)
	f.progress(good, 409)
	waiting := f.claim(false, 200)
	if waiting == nil || waiting.ID != queued {
		t.Fatal("waiting turn not claimed")
	}
	f.publish(f.resultBody(waiting, "done"), 200)
	f.submit("command", "/status")
	status := f.claim(false, 200)
	if status == nil || status.Kind != "command" {
		t.Fatal("status not claimed")
	}
	f.progress(f.progressBody(status, 1, progressText), 409)
	f.publish(f.resultBody(status, "Idle."), 200)
	// A reply choice is claimed as an action on the turn lane.
	f.submit("prompt", "with choices")
	turn := f.claim(false, 200)
	p := f.resultBody(turn, "Pick one")
	p["inline_keyboard"] = aiTestChoices
	f.publish(p, 200)
	callback := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("action", callback), 201)
	action := f.claim(false, 200)
	if action == nil || action.Kind != "action" {
		t.Fatal("action not claimed")
	}
	f.progress(f.progressBody(action, 1, progressText), 200)
	// A recalled source makes the outcome unknown; progress is then stale.
	source := f.history()[0]
	f.req("DELETE", f.root+"/messages/"+source.ID, f.owner.Token, nil, 200)
	f.progress(f.progressBody(action, 2, progressText), 409)
	// The first turn stays completed for its retention; the recalled one is gone.
	if v, _ := f.watch(f.owner.Token, "", 200); len(v.Turns) != 1 || v.Turns[0].State != "completed" || v.Turns[0].Source == source.ID {
		t.Fatalf("recalled turn still shown: %+v", v.Turns)
	}
}

func TestAIProgressContinueIsATurn(t *testing.T) {
	f, _ := newProgressFixture(t, time.Second)
	poll := func() *aiJob {
		r := f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": 2}, 200)
		var v aiClaimValue
		decodeResponse(t, r, &v)
		return v.Job
	}
	if poll() != nil {
		t.Fatal("first poll claimed work")
	}
	f.submit("command", "/continue")
	job := poll()
	if job == nil || job.Kind != "command" || job.Text != "/continue" {
		t.Fatalf("continuation not claimed: %+v", job)
	}
	f.progress(f.progressBody(job, 1, progressThinking), 200)
	if v, _ := f.watch(f.owner.Token, "", 200); len(v.Turns) != 1 || v.Turns[0].Source != f.history()[0].ID {
		t.Fatalf("continuation progress not visible: %+v", v)
	}
}

func TestAIProgressReadAuthority(t *testing.T) {
	f, _ := newProgressFixture(t, time.Second)
	f.start()
	v, _ := f.watch(f.owner.Token, "", 200)
	for _, q := range []string{"?epoch=x&after=1", "?after=1", "?epoch=" + v.Epoch, "?epoch=" + v.Epoch + "&after=-1", "?epoch=" + v.Epoch + "&after=%2B1",
		"?epoch=" + v.Epoch + "&after=01", "?epoch=" + v.Epoch + "&after=1.0", "?epoch=" + v.Epoch + "&after=99999999999999999999", "?epoch=" + v.Epoch + "&after=0&epoch=" + v.Epoch,
		"?epoch=" + v.Epoch + "&after=0&x=1", "?x=1", "?epoch=" + strings.ToUpper(v.Epoch) + "&after=0", "?%zz"} {
		f.watch(f.owner.Token, q, 400)
	}
	assertStatus(t, authenticatedRequest(t, f.h, "GET", "/api/v1/timelines/default/ai/progress", "", f.owner.Token), 404)
	assertStatus(t, authenticatedRequest(t, f.h, "GET", "/api/v1/timelines/"+testAIID(t)+"/ai/progress", "", f.owner.Token), 404)
	var other timelineEntry
	decodeResponse(t, f.req("POST", "/api/v1/timelines", f.owner.Token, map[string]string{"name": "Other"}, 201), &other)
	assertStatus(t, authenticatedRequest(t, f.h, "GET", "/api/v1/timelines/"+other.ID+"/ai/progress", "", f.owner.Token), 404)
	// Integration tokens are refused, including the connector's own.
	f.watch(f.token, "", 403)
	var reader issuedIntegration
	decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]string{"name": "reader", "scope": "read"}, 201), &reader)
	f.watch(reader.Token, "", 403)
	f.watch("", "", 401)
	// Only current AI operators may watch.
	f.store.aiOperators = parseAIOperators(f.owner.Device.ID)
	f.watch(f.peer.Token, "", 403)
	f.watch(f.owner.Token, "", 200)
	f.toggle(false)
	f.watch(f.owner.Token, "", 409)
}

func TestAIProgressLongPoll(t *testing.T) {
	f, _ := newProgressFixture(t, 5*time.Second)
	f.start()
	f.submit("prompt", "hello")
	job := f.claim(false, 200)
	f.progress(f.progressBody(job, 1, progressThinking), 200)
	v, _ := f.watch(f.owner.Token, "", 200)
	timed := func(query string) (aiProgressView, time.Duration) {
		start := time.Now()
		got, _ := f.watch(f.owner.Token, query, 200)
		return got, time.Since(start)
	}
	// A different epoch or revision answers at once with the current state.
	for _, q := range []string{fmt.Sprintf("?epoch=%s&after=%d", testAIID(t), v.Revision), fmt.Sprintf("?epoch=%s&after=%d", v.Epoch, v.Revision+1), fmt.Sprintf("?epoch=%s&after=0", v.Epoch)} {
		if got, took := timed(q); took > 2*time.Second || got.Revision != v.Revision || len(got.Turns) != 1 {
			t.Fatalf("mismatched cursor %s did not answer immediately: %v %+v", q, took, got)
		}
	}
	// A matching cursor wakes on the next change.
	type result struct {
		v    aiProgressView
		took time.Duration
	}
	done := make(chan result, 1)
	go func() {
		start := time.Now()
		w := authenticatedRequest(t, f.h, "GET", f.root+"/ai/progress"+cursor(v), "", f.owner.Token)
		var got aiProgressView
		if w.Code == 200 {
			_ = json.Unmarshal(w.Body.Bytes(), &got)
		}
		done <- result{got, time.Since(start)}
	}()
	time.Sleep(100 * time.Millisecond)
	f.progress(f.progressBody(job, 2, progressThinking, progressRunning), 200)
	select {
	case r := <-done:
		if r.took > 4*time.Second || r.v.Revision <= v.Revision || len(r.v.Turns) != 1 || r.v.Turns[0].Sequence != 2 {
			t.Fatalf("waiter did not wake with the update: %+v", r)
		}
		v = r.v
	case <-time.After(4 * time.Second):
		t.Fatal("waiter did not wake")
	}
	// A matching cursor also wakes on publication.
	go func() {
		w := authenticatedRequest(t, f.h, "GET", f.root+"/ai/progress"+cursor(v), "", f.owner.Token)
		var got aiProgressView
		_ = json.Unmarshal(w.Body.Bytes(), &got)
		done <- result{v: got}
	}()
	time.Sleep(100 * time.Millisecond)
	reply := f.publish(f.resultBody(job, "Final"), 200)
	select {
	case r := <-done:
		if len(r.v.Turns) != 1 || r.v.Turns[0].State != "completed" || r.v.Turns[0].Message != reply {
			t.Fatalf("waiter did not see completion: %+v", r.v)
		}
		v = r.v
	case <-time.After(4 * time.Second):
		t.Fatal("waiter did not wake on publication")
	}
	// Cancellation ends a wait promptly and writes nothing.
	ctx, cancel := context.WithCancel(t.Context())
	r := httptest.NewRequestWithContext(ctx, "GET", "http://127.0.0.1"+f.root+"/ai/progress"+cursor(v), nil)
	r.Header.Set("Authorization", "Bearer "+f.owner.Token)
	w := httptest.NewRecorder()
	go func() { time.Sleep(100 * time.Millisecond); cancel() }()
	start := time.Now()
	f.h.ServeHTTP(w, r)
	if time.Since(start) > 2*time.Second || w.Body.Len() != 0 {
		t.Fatalf("cancelled wait: %v %q", time.Since(start), w.Body.String())
	}
	// Without a change the wait times out and returns the unchanged state.
	short, _ := newProgressFixture(t, 200*time.Millisecond)
	short.start()
	idle, _ := short.watch(short.owner.Token, "", 200)
	start = time.Now()
	again, _ := short.watch(short.owner.Token, cursor(idle), 200)
	if took := time.Since(start); took < 200*time.Millisecond || again.Epoch != idle.Epoch || again.Revision != idle.Revision || len(again.Turns) != 0 {
		t.Fatalf("timeout returned %v after %v", again, took)
	}
}

func TestAIProgressDropsTurnsThatLeftClaimed(t *testing.T) {
	for _, mode := range []string{"recall", "edit", "heartbeat", "disable", "clear", "owner revoked", "timeout sweep"} {
		t.Run(mode, func(t *testing.T) {
			f, _ := newProgressFixture(t, time.Second)
			f.start()
			q := f.input("prompt", "active")
			f.req("POST", f.root+"/interactions", f.peer.Token, q, 201)
			job := f.claim(false, 200)
			f.progress(f.progressBody(job, 1, progressThinking), 200)
			before, _ := f.watch(f.owner.Token, "", 200)
			if len(before.Turns) != 1 {
				t.Fatal("missing working turn")
			}
			source := f.history()[0]
			switch mode {
			case "recall":
				f.req("DELETE", f.root+"/messages/"+source.ID, f.owner.Token, nil, 200)
			case "edit":
				f.req("PUT", f.root+"/messages/"+source.ID+"/text", f.peer.Token, map[string]any{"text": "changed", "expected_edit_sequence": 0}, 200)
			case "heartbeat":
				if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
					t.Fatal(err)
				}
			case "disable":
				f.toggle(false)
				f.watch(f.owner.Token, "", 409)
				f.toggle(true)
			case "clear":
				info := catalogGetDetail(t, f.h, f.owner.Token, f.settings.TimelineID, true)
				f.req("POST", f.root+"/clear", f.owner.Token, map[string]any{"confirmation": "Delete all", "revision": info.Revision}, 200)
			case "owner revoked":
				f.req("DELETE", "/api/v1/devices/"+f.peer.Device.ID, f.owner.Token, nil, 204)
			case "timeout sweep":
				if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
					t.Fatal(err)
				}
				f.claim(false, 409) // a consequential request fences the job as unknown
			}
			after, raw := f.watch(f.owner.Token, "", 200)
			if len(after.Turns) != 0 || after.Revision == before.Revision {
				t.Fatalf("turn survived %s: %s", mode, raw)
			}
			// The job never becomes a draft again, even for a matching lease.
			f.progress(f.progressBody(job, 2, progressThinking), 409)
		})
	}
}

func TestAIProgressArtifactPublicationCompletes(t *testing.T) {
	f, _ := newProgressFixture(t, time.Second)
	if artifactPoll(f) != nil {
		t.Fatal("first poll claimed work")
	}
	f.submit("prompt", "make files")
	job := artifactPoll(f)
	f.progress(f.progressBody(job, 1, progressRunning), 200)
	body := artifactPrefix(t, f.resultBody(job, "")) + artifactHeader("notes.txt", "text/plain") + "notes" + artifactTestEnd
	var ack struct {
		ID string `json:"message_id"`
	}
	decodeResponse(t, artifactPost(f, body, 200), &ack)
	v, raw := f.watch(f.owner.Token, "", 200)
	if len(v.Turns) != 1 || v.Turns[0].State != "completed" || v.Turns[0].Message != ack.ID || !validID(ack.ID) {
		t.Fatalf("artifact publication did not complete the turn: %s", raw)
	}
}

func TestAIProgressHubNeverRevivesAndStaysBounded(t *testing.T) {
	clock := &progressClock{t: time.Date(2026, 11, 28, 12, 0, 0, 0, time.UTC)}
	h := newAIProgressHub(clock.now)
	timeline, generation := strings.Repeat("a", 32), strings.Repeat("b", 32)
	target := aiProgressTarget{timeline, generation, strings.Repeat("c", 32)}
	text := "draft"
	blocks := []aiProgressBlock{{Type: "text", Text: &text}}
	if seq, ok := h.put(target, "job-1", 1, blocks); !ok || seq != 1 {
		t.Fatal("first put refused")
	}
	// A request that passed its claim check before publication reaches the
	// hub afterwards: it must not turn the reply back into a working draft.
	h.complete(timeline, generation, "job-1", "reply-1")
	if _, ok := h.put(target, "job-1", 2, blocks); ok {
		t.Fatal("late snapshot revived a published job")
	}
	// Same for a publication that the hub learns about only from the database.
	h.put(target, "job-2", 1, blocks)
	v := h.reconcile(timeline, generation, map[string]aiProgressJobState{"job-2": {reply: "reply-2"}})
	if _, ok := h.put(target, "job-2", 2, blocks); ok || len(v.Turns) != 2 || v.Turns[0].Message != "reply-1" || v.Turns[1].Message != "reply-2" {
		t.Fatalf("database completion not applied: %+v", v)
	}
	h.put(target, "job-3", 1, blocks)
	h.reconcile(timeline, generation, map[string]aiProgressJobState{"job-3": {}})
	if _, ok := h.put(target, "job-3", 2, blocks); ok {
		t.Fatal("dropped job revived")
	}
	// Bounded per timeline, preferring to evict completed entries.
	for i := range 20 {
		h.put(target, fmt.Sprint("live-", i), 1, blocks)
	}
	v = h.reconcile(timeline, generation, nil)
	if len(v.Turns) != aiProgressMaxEntries || v.Turns[len(v.Turns)-1].State != "working" {
		t.Fatalf("unbounded entries: %d", len(v.Turns))
	}
	// A new generation drops the previous entries; a new timeline drops the old one.
	other := aiProgressTarget{timeline, strings.Repeat("d", 32), target.source}
	h.put(other, "fresh", 1, blocks)
	if v = h.reconcile(timeline, other.generation, nil); len(v.Turns) != 1 {
		t.Fatalf("old generation survived: %+v", v.Turns)
	}
	moved := aiProgressTarget{strings.Repeat("e", 32), other.generation, target.source}
	h.put(moved, "moved", 1, blocks)
	if v = h.reconcile(timeline, other.generation, nil); len(v.Turns) != 0 || v.Revision != 0 {
		t.Fatalf("previous timeline survived: %+v", v)
	}
	for i := range 2 * aiProgressMaxBuried {
		h.complete(moved.timeline, moved.generation, fmt.Sprint("done-", i), "m")
	}
	if len(h.buried) > aiProgressMaxBuried {
		t.Fatalf("tombstones unbounded: %d", len(h.buried))
	}
	clock.advance(aiProgressBuriedFor)
	h.reconcile(moved.timeline, moved.generation, nil)
	if len(h.buried) != 0 {
		t.Fatal("tombstones did not expire")
	}
}
