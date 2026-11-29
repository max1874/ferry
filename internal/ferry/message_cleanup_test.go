package ferry

import (
	"bytes"
	"context"
	"fmt"
	"io"
	"log"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
)

// Shared by the expiry, auto-cleanup and tag tests. The handler clock is
// injectable; message creation and the sweeper use explicit times.
type lifecycleApp struct {
	t     *testing.T
	h     http.Handler
	store *Store
	clock *progressClock
	dev   claimResponse
}

func newLifecycleApp(t *testing.T) *lifecycleApp {
	t.Helper()
	a := &lifecycleApp{t: t, store: openTestStore(t), clock: &progressClock{t: time.Now().UTC()}}
	a.h = newHandler(a.store, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, a.clock.now)
	a.dev = joinEditDevice(t, a.h, "Lifecycle Mac")
	return a
}

func (a *lifecycleApp) call(method, path, body string, want int) *httptest.ResponseRecorder {
	a.t.Helper()
	return a.callAs(a.dev.Token, method, path, body, want)
}

func (a *lifecycleApp) callAs(token, method, path, body string, want int) *httptest.ResponseRecorder {
	a.t.Helper()
	w := authenticatedRequest(a.t, a.h, method, path, body, token)
	if w.Code != want {
		a.t.Fatalf("%s %s = %d, want %d: %s", method, path, w.Code, want, w.Body.String())
	}
	return w
}

func (a *lifecycleApp) callCode(method, path, body string, want int, code string) {
	a.t.Helper()
	if got := errorCode(a.t, a.call(method, path, body, want)); got != code {
		a.t.Fatalf("%s %s error code = %q, want %q", method, path, got, code)
	}
}

func scopeBase(id string) string {
	if id == defaultTimelineID {
		return "/api/v1/timelines/default"
	}
	return "/api/v1/timelines/" + id
}

func (a *lifecycleApp) send(base, body string) Message {
	a.t.Helper()
	var m Message
	decodeResponse(a.t, a.call("POST", base+"/messages/text", body, 201), &m)
	return m
}

func (a *lifecycleApp) upload(token, base, name, contents string, expiry ...string) *httptest.ResponseRecorder {
	a.t.Helper()
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	part, err := writer.CreateFormFile("file", name)
	if err != nil {
		a.t.Fatal(err)
	}
	if _, err := part.Write([]byte(contents)); err != nil {
		a.t.Fatal(err)
	}
	if err := writer.Close(); err != nil {
		a.t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "http://127.0.0.1"+base+"/messages/file", &body)
	r.Header.Set("Content-Type", writer.FormDataContentType())
	r.Header.Set("Authorization", "Bearer "+token)
	for _, value := range expiry {
		r.Header.Add("X-Ferry-Expires-In", value)
	}
	w := httptest.NewRecorder()
	a.h.ServeHTTP(w, r)
	return w
}

func (a *lifecycleApp) count(want int, query string, args ...any) {
	a.t.Helper()
	catalogDBCount(a.t, a.store, want, query, args...)
}

func (a *lifecycleApp) sweep(now time.Time, want int) {
	a.t.Helper()
	if n, err := a.store.sweep(a.t.Context(), now); err != nil || n != want {
		a.t.Fatalf("sweep at %s removed %d (want %d): %v", now.Format(time.RFC3339Nano), n, want, err)
	}
}

func (a *lifecycleApp) issue(scope string) string {
	a.t.Helper()
	var issued issuedIntegration
	decodeResponse(a.t, a.call("POST", integrationSettingsPath, fmt.Sprintf(`{"name":"Tool %s","scope":%q}`, scope, scope), 201), &issued)
	return issued.Token
}

func (a *lifecycleApp) retracted(base string) []string {
	a.t.Helper()
	var page struct {
		IDs []string `json:"retracted_ids"`
	}
	decodeResponse(a.t, a.call("GET", base+"/messages?after=1000000&after_retraction=0&limit=200", "", 200), &page)
	return page.IDs
}

func mustTime(t *testing.T, layout, value string) time.Time {
	t.Helper()
	parsed, err := time.Parse(layout, value)
	if err != nil {
		t.Fatal(err)
	}
	return parsed
}

func assertExpiry(t *testing.T, m Message, seconds int64) time.Time {
	t.Helper()
	created := mustTime(t, time.RFC3339Nano, m.CreatedAt)
	expires := mustTime(t, time.RFC3339, m.ExpiresAt)
	lifetime := expires.Sub(created)
	if m.ExpiresAt != expires.UTC().Format(expiresAtLayout) || lifetime < time.Duration(seconds)*time.Second || lifetime >= time.Duration(seconds+1)*time.Second {
		t.Fatalf("expires_at %q is not created_at %q + %d s rounded up to the second", m.ExpiresAt, m.CreatedAt, seconds)
	}
	return expires
}

func TestExpiresInBodyValidation(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Expiring")
	for _, base := range []string{"/api/v1", scopeBase(defaultTimelineID), scopeBase(named.ID)} {
		for _, tc := range []struct {
			name, field string
			seconds     int64 // 0: the request must be rejected
		}{
			{"minimum", `,"expires_in":60`, 60},
			{"maximum", `,"expires_in":31536000`, 31536000},
			{"below minimum", `,"expires_in":59`, 0},
			{"above maximum", `,"expires_in":31536001`, 0},
			{"zero", `,"expires_in":0`, 0},
			{"negative", `,"expires_in":-60`, 0},
			{"fraction", `,"expires_in":60.5`, 0},
			{"integral fraction", `,"expires_in":60.0`, 0},
			{"exponent", `,"expires_in":6e1`, 0},
			{"string", `,"expires_in":"60"`, 0},
			{"null", `,"expires_in":null`, 0},
			{"boolean", `,"expires_in":true`, 0},
			{"overflow", `,"expires_in":99999999999999999999`, 0},
			{"duplicate", `,"expires_in":60,"expires_in":60`, 0},
			{"other spelling", `,"expiresIn":60`, 0},
		} {
			body := `{"text":"expiring note"` + tc.field + `}`
			if tc.seconds == 0 {
				a.callCode("POST", base+"/messages/text", body, 400, "invalid_request")
				continue
			}
			w := a.call("POST", base+"/messages/text", body, 201)
			assertJSONKeys(t, w.Body.Bytes(), tc.name, []string{"created_at", "expires_at", "id", "is_current_device", "kind", "sender_id", "sender_kind", "sender_name", "sequence", "text"})
			var m Message
			decodeResponse(t, w, &m)
			assertExpiry(t, m, tc.seconds)
		}
	}
	plain := a.send("/api/v1", `{"text":"no expiry"}`)
	if plain.ExpiresAt != "" {
		t.Fatal("a send without expires_in expires")
	}
	// The field belongs to sends only; edits never change expiry.
	a.callCode("PUT", "/api/v1/messages/"+plain.ID+"/text", `{"text":"x","expected_edit_sequence":0,"expires_in":60}`, 400, "invalid_request")
	a.callCode("PUT", "/api/v1/messages/"+plain.ID+"/favorite", `{"favorite":true,"expires_in":60}`, 400, "invalid_request")
	a.count(0, `SELECT COUNT(*) FROM messages WHERE id=? AND expires_at IS NOT NULL`, plain.ID)
}

func TestExpiresInHeaderValidation(t *testing.T) {
	a := newLifecycleApp(t)
	blobs := func() int {
		entries, err := os.ReadDir(a.store.blobsDir)
		if err != nil {
			t.Fatal(err)
		}
		return len(entries)
	}
	for _, tc := range []struct {
		name    string
		values  []string
		seconds int64 // -1: rejected
	}{
		{"absent", nil, 0},
		{"minimum", []string{"60"}, 60},
		{"maximum", []string{"31536000"}, 31536000},
		{"below minimum", []string{"59"}, -1},
		{"above maximum", []string{"31536001"}, -1},
		{"zero", []string{"0"}, -1},
		{"leading zero", []string{"060"}, -1},
		{"plus sign", []string{"+60"}, -1},
		{"minus sign", []string{"-60"}, -1},
		{"surrounding space", []string{" 60"}, -1},
		{"empty", []string{""}, -1},
		{"exponent", []string{"6e1"}, -1},
		{"fraction", []string{"60.0"}, -1},
		{"list", []string{"60,60"}, -1},
		{"repeated header", []string{"60", "60"}, -1},
		{"overflow", []string{"99999999999999999999"}, -1},
	} {
		before := blobs()
		w := a.upload(a.dev.Token, "/api/v1", "note.txt", "bytes", tc.values...)
		if tc.seconds < 0 {
			if w.Code != 400 || errorCode(t, w) != "invalid_request" || blobs() != before {
				t.Fatalf("%s: rejected header was not a clean invalid_request: %d %s", tc.name, w.Code, w.Body.String())
			}
			continue
		}
		assertStatus(t, w, 201)
		var m Message
		decodeResponse(t, w, &m)
		if tc.seconds == 0 {
			if m.ExpiresAt != "" {
				t.Fatal("upload without the header expires")
			}
			continue
		}
		assertExpiry(t, m, tc.seconds)
	}
	// Scoped uploads and read_write tokens carry the same option; read tokens cannot send.
	named := catalogCreate(t, a.h, a.dev.Token, "Files")
	writer, reader := a.issue("read_write"), a.issue("read")
	w := a.upload(writer, scopeBase(named.ID), "tool.txt", "tool bytes", "3600")
	assertStatus(t, w, 201)
	var m Message
	decodeResponse(t, w, &m)
	assertExpiry(t, m, 3600)
	assertStatus(t, a.upload(reader, scopeBase(named.ID), "tool.txt", "tool bytes", "3600"), 403)
	var text Message
	decodeResponse(t, a.callAs(writer, "POST", "/api/v1/messages/text", `{"text":"from a tool","expires_in":120}`, 201), &text)
	assertExpiry(t, text, 120)
	a.callAs(reader, "POST", "/api/v1/messages/text", `{"text":"from a tool","expires_in":120}`, 403)
}

func TestExpiresAtInEveryRowShapeButTheLegacyFeed(t *testing.T) {
	a := newLifecycleApp(t)
	m := a.send("/api/v1", `{"text":"searchable expiring","expires_in":3600}`)
	expires := m.ExpiresAt
	a.call("PUT", "/api/v1/messages/"+m.ID+"/favorite", `{"favorite":true}`, 200)
	var edited Message
	decodeResponse(t, a.call("PUT", "/api/v1/messages/"+m.ID+"/text", `{"text":"searchable expiring, edited","expected_edit_sequence":0}`, 200), &edited)
	if edited.ExpiresAt != expires {
		t.Fatal("an edit changed or dropped expires_at")
	}
	var legacy struct{ Messages []map[string]any }
	decodeResponse(t, a.call("GET", "/api/v1/messages", "", 200), &legacy)
	if len(legacy.Messages) != 1 {
		t.Fatalf("legacy feed: %+v", legacy)
	}
	assertMapKeys(t, legacy.Messages[0], "v1.0.5 row", []string{"created_at", "id", "is_current_device", "kind", "sender_kind", "sender_name", "sequence", "text"})
	type rows struct {
		Messages []Message `json:"messages"`
		Edits    []Message `json:"edited_messages"`
	}
	for _, path := range []string{
		"/api/v1/messages?live_only=1", "/api/v1/timelines/default/messages", "/api/v1/messages?history=timeline",
		"/api/v1/messages?history=favorites", "/api/v1/search?q=searchable", "/api/v1/messages?after=1000&after_edit=0",
	} {
		var page rows
		decodeResponse(t, a.call("GET", path, "", 200), &page)
		all := append(page.Messages, page.Edits...)
		if len(all) != 1 || all[0].ID != m.ID || all[0].ExpiresAt != expires {
			t.Fatalf("%s: missing expires_at: %+v", path, page)
		}
	}
	manifest := getExport(t, a.h, a.dev.Token, "")
	if len(manifest.Items) != 1 || manifest.Items[0].ExpiresAt != expires || strings.Contains(manifest.Items[0].Entry, expires) {
		t.Fatalf("export item: %+v", manifest.Items)
	}
}

func TestExpirySweepRecallsDueMessages(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Elsewhere")
	tag := a.createTag(`{"name":"Keep","color":"blue","scope":"all"}`)
	text := a.send("/api/v1", `{"text":"short lived","expires_in":60}`)
	w := a.upload(a.dev.Token, "/api/v1", "short.txt", "short bytes", "60")
	assertStatus(t, w, 201)
	var file Message
	decodeResponse(t, w, &file)
	keep := a.send("/api/v1", `{"text":"kept"}`)
	later := a.send(scopeBase(named.ID), `{"text":"later","expires_in":3600}`)
	for _, m := range []Message{text, file, keep} {
		a.call("PUT", "/api/v1/messages/"+m.ID+"/favorite", `{"favorite":true}`, 200)
		a.tag(scopeBase(defaultTimelineID), []string{m.ID}, []string{tag.ID}, nil)
	}
	first, last := assertExpiry(t, text, 60), assertExpiry(t, file, 60)
	if last.Before(first) {
		first, last = last, first
	}
	a.sweep(first.Add(-time.Second), 0)
	a.count(4, `SELECT COUNT(*) FROM messages`)
	a.sweep(last, 2)
	a.sweep(last, 0)
	gone := []any{text.ID, file.ID}
	for _, table := range []string{"messages WHERE id", "message_tags WHERE message_id", "message_tag_states WHERE message_id", "message_favorites WHERE message_id"} {
		a.count(0, `SELECT COUNT(*) FROM `+table+` IN (?,?)`, gone...)
	}
	a.count(2, `SELECT COUNT(*) FROM retractions WHERE message_id IN (?,?) AND sequence IS NOT NULL`, gone...)
	catalogBlob(t, a.store, file.ID, "")
	for _, table := range []string{"messages WHERE id", "message_tags WHERE message_id", "message_tag_states WHERE message_id", "message_favorites WHERE message_id"} {
		a.count(1, `SELECT COUNT(*) FROM `+table+`=?`, keep.ID)
	}
	if ids := a.retracted(scopeBase(defaultTimelineID)); !slices.Equal(ids, []string{text.ID, file.ID}) && !slices.Equal(ids, []string{file.ID, text.ID}) {
		t.Fatalf("retraction stream = %v", ids)
	}
	if ids := a.retracted(scopeBase(named.ID)); len(ids) != 0 {
		t.Fatalf("another timeline reported %v", ids)
	}
	a.sweep(assertExpiry(t, later, 3600), 1)
	if ids := a.retracted(scopeBase(named.ID)); !slices.Equal(ids, []string{later.ID}) {
		t.Fatalf("named retraction stream = %v", ids)
	}
	a.count(1, `SELECT COUNT(*) FROM messages`)
}

func TestSweepIsSafeWithManualRecallsAndResumesIntents(t *testing.T) {
	a := newLifecycleApp(t)
	ctx := t.Context()
	var files []Message
	for i := range 20 {
		w := a.upload(a.dev.Token, "/api/v1", fmt.Sprintf("race-%d.txt", i), "race bytes", "60")
		assertStatus(t, w, 201)
		var m Message
		decodeResponse(t, w, &m)
		files = append(files, m)
	}
	due := time.Now().Add(time.Hour)
	// Manual recalls of the same messages race the sweeper; each completes once.
	var wg sync.WaitGroup
	errs := make(chan error, len(files)+1)
	wg.Add(1)
	go func() {
		defer wg.Done()
		_, err := a.store.sweep(ctx, due)
		errs <- err
	}()
	for _, m := range files {
		wg.Add(1)
		go func() {
			defer wg.Done()
			errs <- a.store.RetractMessage(ctx, a.dev.Device.ID, m.ID)
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		if err != nil {
			t.Fatal(err)
		}
	}
	a.count(0, `SELECT COUNT(*) FROM messages`)
	a.count(len(files), `SELECT COUNT(DISTINCT sequence) FROM retractions WHERE sequence IS NOT NULL`)
	for _, m := range files {
		catalogBlob(t, a.store, m.ID, "")
	}
	// An intent recorded by a recall whose cleanup did not run is completed
	// by the next round, like at startup.
	w := a.upload(a.dev.Token, "/api/v1", "pending.txt", "pending bytes")
	var pending Message
	decodeResponse(t, w, &pending)
	if _, err := a.store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, pending.ID, defaultTimelineID); err != nil {
		t.Fatal(err)
	}
	a.sweep(time.Now(), 0)
	a.count(0, `SELECT COUNT(*) FROM messages WHERE id=?`, pending.ID)
	a.count(1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NOT NULL`, pending.ID)
	catalogBlob(t, a.store, pending.ID, "")
}

func TestSweepDrainsBacklogInBatches(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Backlog")
	device := a.dev.Device
	const total = 2*sweepBatch + 44
	for i := range total {
		ctx := t.Context()
		if i%2 == 1 {
			ctx = withTimeline(ctx, named.ID)
		}
		if _, err := a.store.createTextForDevice(ctx, device, fmt.Sprintf("backlog %d", i), 60); err != nil {
			t.Fatal(err)
		}
	}
	keep := a.send("/api/v1", `{"text":"kept"}`)
	a.sweep(time.Now().Add(2*time.Minute), total) // one round, several batches
	a.count(1, `SELECT COUNT(*) FROM messages`)
	a.count(1, `SELECT COUNT(*) FROM messages WHERE id=?`, keep.ID)
	a.count(total, `SELECT COUNT(DISTINCT sequence) FROM retractions WHERE sequence IS NOT NULL`)
}

func TestLifecycleRoutesKeepTheRequestBoundary(t *testing.T) {
	a := newLifecycleApp(t)
	for _, op := range []struct{ method, path, body string }{
		{"PUT", "/api/v1/timelines/default/retention", `{"seconds":60,"expected_seconds":0}`},
		{"POST", tagsPath, `{"name":"X","color":"blue","scope":"all"}`},
		{"POST", "/api/v1/messages/tags", `{"message_ids":["` + strings.Repeat("a", 32) + `"],"add":["` + strings.Repeat("b", 32) + `"]}`},
		{"POST", "/api/v1/messages/text", `{"text":"x","expires_in":60}`},
	} {
		r := httptest.NewRequest(op.method, "http://127.0.0.1"+op.path, strings.NewReader(op.body))
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Authorization", "Bearer "+a.dev.Token)
		r.Header.Set("Origin", "https://evil.example")
		w := httptest.NewRecorder()
		a.h.ServeHTTP(w, r)
		if w.Code != 403 || errorCode(t, w) != "cross_origin_denied" {
			t.Fatalf("%s %s cross-origin = %d %s", op.method, op.path, w.Code, w.Body.String())
		}
		r = httptest.NewRequest("GET", "http://evil.example"+op.path, nil)
		r.Header.Set("Authorization", "Bearer "+a.dev.Token)
		w = httptest.NewRecorder()
		a.h.ServeHTTP(w, r)
		if w.Code != 421 || errorCode(t, w) != "invalid_host" {
			t.Fatalf("GET %s with a foreign Host = %d", op.path, w.Code)
		}
	}
	a.count(0, `SELECT COUNT(*) FROM tags`)
	a.count(0, `SELECT COUNT(*) FROM messages`)
	a.count(0, `SELECT COUNT(*) FROM timelines WHERE retention_seconds IS NOT NULL`)
}

func TestSweepCrashResumesAtStartup(t *testing.T) {
	ctx, dir := t.Context(), t.TempDir()
	store, err := OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	device := syntheticDevice(t, store)
	m, err := store.createExpiringBatchFile(ctx, device, "crash.txt", "text/plain", "", 60, strings.NewReader("crash bytes"))
	if err != nil {
		t.Fatal(err)
	}
	// Record the intents and stop before completing them, as a crash would.
	groups, claimed, err := store.claimDueMessages(ctx, time.Now().Add(time.Hour), sweepBatch)
	if err != nil || claimed != 1 || len(groups) != 1 || groups[0].scope != defaultTimelineID || !slices.Equal(groups[0].ids, []string{m.ID}) {
		t.Fatalf("claimed %v %d %v", groups, claimed, err)
	}
	if page, err := store.history(ctx, historyQuery{limit: 10}); err != nil || len(page.Messages) != 0 {
		t.Fatalf("a claimed message stayed visible: %+v %v", page.Messages, err)
	}
	store.Close()
	store, err = OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM messages`)
	catalogDBCount(t, store, 1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NOT NULL`, m.ID)
	catalogBlob(t, store, m.ID, "")
}

type lineSignal struct {
	mu    sync.Mutex
	lines []string
	ch    chan struct{}
}

func (l *lineSignal) Write(p []byte) (int, error) {
	l.mu.Lock()
	l.lines = append(l.lines, string(p))
	l.mu.Unlock()
	select {
	case l.ch <- struct{}{}:
	default:
	}
	return len(p), nil
}

func TestRunSweeperRoundsLogsAndStops(t *testing.T) {
	a := newLifecycleApp(t)
	w := a.upload(a.dev.Token, "/api/v1", "blocked.txt", "blocked bytes", "60")
	var blocked Message
	decodeResponse(t, w, &blocked)
	path := filepath.Join(a.store.blobsDir, blocked.ID+".blob")
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(path, 0o700); err != nil { // cleanup must fail and be retried
		t.Fatal(err)
	}
	rounds := make(chan struct{})
	future := time.Now().Add(time.Hour)
	now := func() time.Time {
		rounds <- struct{}{}
		return future
	}
	logs := &lineSignal{ch: make(chan struct{}, 1)}
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan struct{})
	go func() {
		defer close(done)
		a.store.runSweeper(ctx, log.New(logs, "", 0), now, time.Millisecond)
	}()
	wait := func(ch <-chan struct{}, what string) {
		t.Helper()
		select {
		case <-ch:
		case <-time.After(10 * time.Second):
			t.Fatalf("timed out waiting for %s", what)
		}
	}
	wait(rounds, "the startup round")
	wait(logs.ch, "the cleanup failure log")
	logs.mu.Lock()
	logged := strings.Join(logs.lines, "")
	logs.mu.Unlock()
	if !strings.Contains(logged, "message cleanup failed") || strings.Contains(logged, a.dev.Token) {
		t.Fatalf("unexpected log: %q", logged)
	}
	a.count(0, `SELECT COUNT(*) FROM messages WHERE id=? AND history_starred IS NOT NULL`, blocked.ID)
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	// Two more rounds: at least one complete round ran after the repair.
	wait(rounds, "a later round")
	wait(rounds, "a later round")
	cancel()
	for {
		select {
		case <-rounds: // let a round already in progress observe cancellation
			continue
		case <-done:
		case <-time.After(10 * time.Second):
			t.Fatal("the sweeper did not stop")
		}
		break
	}
	a.count(1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NOT NULL`, blocked.ID)
	a.count(0, `SELECT COUNT(*) FROM messages`)
}

func TestTimelineRetentionRoutesAndSweep(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Scratch")
	retention := func(id string) string { return "/api/v1/timelines/" + id + "/retention" }
	get := func(path string) retentionSetting {
		t.Helper()
		var s retentionSetting
		decodeResponse(t, a.call("GET", path, "", 200), &s)
		return s
	}
	w := a.call("GET", retention("default"), "", 200)
	assertJSONKeys(t, w.Body.Bytes(), "retention", []string{"retention_seconds"})
	for _, query := range []string{"seconds=59", "seconds=31536001", "seconds=0", "seconds=abc", "seconds=", "seconds=060", "seconds=%2B60",
		"seconds=60&seconds=60", "seconds=60&extra=1", "limit=1", "seconds=1e3"} {
		a.callCode("GET", retention("default")+"?"+query, "", 400, "invalid_request")
	}
	for _, id := range []string{strings.Repeat("f", 32), "not-a-timeline"} {
		a.callCode("GET", retention(id), "", 404, "timeline_not_found")
		a.callCode("PUT", retention(id), `{"seconds":60,"expected_seconds":0}`, 404, "timeline_not_found")
	}
	for _, body := range []string{`{}`, `{"seconds":60}`, `{"expected_seconds":0}`, `{"seconds":60,"expected_seconds":0,"extra":1}`,
		`{"seconds":null,"expected_seconds":0}`, `{"seconds":60.5,"expected_seconds":0}`, `{"seconds":"60","expected_seconds":0}`,
		`{"seconds":59,"expected_seconds":0}`, `{"seconds":-60,"expected_seconds":0}`, `{"seconds":31536001,"expected_seconds":0}`,
		`{"seconds":60,"expected_seconds":59}`, `{"seconds":60,"seconds":60,"expected_seconds":0}`, `[60,0]`, `{"seconds":60,"expected_seconds":0}{}`} {
		a.callCode("PUT", retention("default"), body, 400, "invalid_request")
	}
	if r := authenticatedRequest(t, a.h, "PUT", retention("default"), "", a.dev.Token); r.Code != 415 {
		t.Fatalf("missing JSON content type = %d", r.Code)
	}
	a.call("PUT", retention("default"), `{"seconds":`+strings.Repeat(" ", 2048)+`60,"expected_seconds":0}`, 413)
	a.callCode("PUT", retention("default"), `{"seconds":3600,"expected_seconds":60}`, 409, "timeline_changed")
	for _, scope := range []string{"read", "read_write"} {
		token := a.issue(scope)
		a.callAs(token, "GET", retention("default"), "", 403)
		a.callAs(token, "GET", retention("default")+"?seconds=60", "", 403)
		a.callAs(token, "PUT", retention("default"), `{"seconds":60,"expected_seconds":0}`, 403)
	}

	// Ages are set directly; the server and sweeper clocks are injected.
	now := a.clock.now()
	aged := func(base string, age time.Duration, text string) Message {
		t.Helper()
		m := a.send(base, fmt.Sprintf(`{"text":%q}`, text))
		m.CreatedAt = now.Add(-age).Format(time.RFC3339Nano)
		if _, err := a.store.db.Exec(`UPDATE messages SET created_at=? WHERE id=?`, m.CreatedAt, m.ID); err != nil {
			t.Fatal(err)
		}
		return m
	}
	tag := a.createTag(`{"name":"Old","color":"red","scope":"all"}`)
	oldest := aged("/api/v1", 2*time.Hour, "two hours")
	middle := aged("/api/v1", 30*time.Minute, "half an hour")
	fresh := aged("/api/v1", 0, "just now")
	elsewhere := aged(scopeBase(named.ID), 2*time.Hour, "untouched")
	a.call("PUT", "/api/v1/messages/"+oldest.ID+"/favorite", `{"favorite":true}`, 200)
	a.tag(scopeBase(defaultTimelineID), []string{oldest.ID}, []string{tag.ID}, nil)
	for seconds, want := range map[int64]int64{3600: 1, 60: 2, 31536000: 0, 7200 - 1: 1} {
		s := get(fmt.Sprintf("%s?seconds=%d", retention("default"), seconds))
		if s.RetentionSeconds != 0 || s.Affected == nil || *s.Affected != want {
			t.Fatalf("preview %d = %+v, want %d", seconds, s, want)
		}
	}
	var saved map[string]int64
	decodeResponse(t, a.call("PUT", retention("default"), `{"seconds":3600,"expected_seconds":0}`, 200), &saved)
	if len(saved) != 1 || saved["retention_seconds"] != 3600 {
		t.Fatalf("PUT response = %v", saved)
	}
	a.callCode("PUT", retention("default"), `{"seconds":60,"expected_seconds":0}`, 409, "timeline_changed")
	if s := get(retention("default")); s.RetentionSeconds != 3600 || s.Affected != nil {
		t.Fatalf("stored setting = %+v", s)
	}
	var list struct{ Timelines []map[string]any }
	decodeResponse(t, a.call("GET", catalogPath, "", 200), &list)
	if list.Timelines[0]["retention_seconds"] != float64(3600) {
		t.Fatalf("catalog entry: %v", list.Timelines[0])
	}
	if _, set := list.Timelines[1]["retention_seconds"]; set {
		t.Fatal("a timeline without auto-cleanup lists retention_seconds")
	}
	detail := authenticatedRequest(t, a.h, "GET", catalogPath+"/default", "", a.dev.Token)
	assertJSONKeys(t, detail.Body.Bytes(), "detail", []string{"id", "name", "revision", "message_count", "retention_seconds"})

	a.sweep(now, 1)
	for _, table := range []string{"messages WHERE id", "message_tags WHERE message_id", "message_tag_states WHERE message_id", "message_favorites WHERE message_id"} {
		a.count(0, `SELECT COUNT(*) FROM `+table+`=?`, oldest.ID)
	}
	a.count(3, `SELECT COUNT(*) FROM messages WHERE id IN (?,?,?)`, middle.ID, fresh.ID, elsewhere.ID)
	if ids := a.retracted(scopeBase(defaultTimelineID)); !slices.Equal(ids, []string{oldest.ID}) {
		t.Fatalf("retractions = %v", ids)
	}
	a.sweep(now.Add(30*time.Minute+time.Second), 1) // the middle message reaches one hour
	a.count(0, `SELECT COUNT(*) FROM messages WHERE id=?`, middle.ID)
	a.call("PUT", retention("default"), `{"seconds":0,"expected_seconds":3600}`, 200)
	a.sweep(now.Add(48*time.Hour), 0)
	var off struct{ Timelines []map[string]any }
	decodeResponse(t, a.call("GET", catalogPath, "", 200), &off)
	if _, set := off.Timelines[0]["retention_seconds"]; set {
		t.Fatal("auto-cleanup turned off is still listed")
	}

	// A named timeline keeps its setting until removed with the timeline.
	a.call("PUT", retention(named.ID), `{"seconds":60,"expected_seconds":0}`, 200)
	a.sweep(now, 1)
	a.count(0, `SELECT COUNT(*) FROM messages WHERE id=?`, elsewhere.ID)
	var info timelineInfo
	decodeResponse(t, a.call("GET", catalogPath+"/"+named.ID, "", 200), &info)
	if info.RetentionSeconds != 60 {
		t.Fatalf("named detail = %+v", info)
	}
	a.call("DELETE", catalogPath+"/"+named.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	a.callCode("GET", retention(named.ID), "", 404, "timeline_not_found")
	a.count(0, `SELECT COUNT(*) FROM timelines WHERE retention_seconds IS NOT NULL`)
}

func TestManagedTimelineRetention(t *testing.T) {
	h, store := newDefaultAITestApp(t)
	owner := joinEditDevice(t, h, "AI Mac")
	st := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	if !validID(st.TimelineID) {
		t.Fatalf("no managed timeline: %+v", st)
	}
	m, err := store.CreateTextForDevice(withTimeline(t.Context(), st.TimelineID), owner.Device, "managed history")
	if err != nil {
		t.Fatal(err)
	}
	path := "/api/v1/timelines/" + st.TimelineID + "/retention"
	assertStatus(t, authenticatedRequest(t, h, "PUT", path, `{"seconds":86400,"expected_seconds":0}`, owner.Token), 200)
	w := authenticatedRequest(t, h, "GET", catalogPath+"/"+st.TimelineID, "", owner.Token)
	assertJSONKeys(t, w.Body.Bytes(), "managed detail", []string{"id", "name", "protected", "revision", "message_count", "retention_seconds"})
	var info timelineInfo
	decodeResponse(t, w, &info)
	if info.RetentionSeconds != 86400 || !info.Protected {
		t.Fatalf("managed detail = %+v", info)
	}
	if n, err := store.sweep(t.Context(), time.Now().Add(86401*time.Second)); err != nil || n != 1 {
		t.Fatalf("managed sweep = %d, %v", n, err)
	}
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM messages WHERE id=?`, m.ID)
}
