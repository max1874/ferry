package ferry

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"mime"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func artifactPoll(f *aiFixture) *aiJob {
	f.t.Helper()
	r := f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{"client_id": f.client, "busy": false, "controls_version": 2, "media_version": 1}, 200)
	var v aiClaimValue
	decodeResponse(f.t, r, &v)
	return v.Job
}
func artifactJob(t *testing.T, text string) (*aiFixture, map[string]any) {
	t.Helper()
	f := newJobsFixture(t)
	if artifactPoll(f) != nil {
		t.Fatal("first poll claimed work")
	}
	f.submit("prompt", "make files")
	return f, f.resultBody(artifactPoll(f), text)
}

const artifactTestCT = "multipart/form-data; boundary=cut"
const artifactTestEnd = "\r\n--cut--\r\n"

func artifactPrefix(t *testing.T, p any) string {
	t.Helper()
	raw, err := json.Marshal(p)
	if err != nil {
		t.Fatal(err)
	}
	return "--cut\r\nContent-Disposition: form-data; name=result\r\n\r\n" + string(raw)
}
func artifactHeader(name, media string) string {
	return "\r\n--cut\r\nContent-Disposition: " + mime.FormatMediaType("form-data", map[string]string{"name": "file", "filename": name}) + "\r\nContent-Type: " + media + "\r\n\r\n"
}
func artifactRequest(ctx context.Context, f *aiFixture, token string, body io.Reader) *httptest.ResponseRecorder {
	r := httptest.NewRequestWithContext(ctx, "POST", "http://localhost/api/v1/ai/result", body)
	r.Header.Set("Content-Type", artifactTestCT)
	if token != "" {
		r.Header.Set("Authorization", "Bearer "+token)
	}
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, r)
	return w
}
func artifactPost(f *aiFixture, body string, want int) *httptest.ResponseRecorder {
	f.t.Helper()
	w := artifactRequest(f.t.Context(), f, f.token, strings.NewReader(body))
	assertStatus(f.t, w, want)
	return w
}
func artifactDisk(t *testing.T, f *aiFixture, want int) {
	t.Helper()
	entries, err := os.ReadDir(f.store.blobsDir)
	if err != nil {
		t.Fatal(err)
	}
	if len(entries) != want {
		t.Fatalf("blob dir after request: %v, want %d entries", entries, want)
	}
	var busy int
	if err := f.store.db.QueryRow(`SELECT count(*) FROM ai_artifact_intake`).Scan(&busy); err != nil || busy != 0 {
		t.Fatalf("intake retained: %d (%v)", busy, err)
	}
}

func TestAIArtifactsReturnTripAndLostAck(t *testing.T) {
	f, p := artifactJob(t, "Here are both originals.")
	p["inline_keyboard"] = aiTestChoices
	a := artifactHeader("diagram.png", "image/png") + "\x89PNG\x00original"
	b := artifactHeader("notes.txt", "text/plain") + "notes"
	prefix := artifactPrefix(t, p)
	body := prefix + a + b + artifactTestEnd
	// Real HTTP, no predeclared Content-Length: discard the first response
	// body. Visible output must already be durable without observing its ACK.
	h := httptest.NewServer(f.h)
	defer h.Close()
	r, err := http.NewRequestWithContext(t.Context(), "POST", h.URL+"/api/v1/ai/result", io.NopCloser(strings.NewReader(body)))
	if err != nil {
		t.Fatal(err)
	}
	r.Header.Set("Authorization", "Bearer "+f.token)
	r.Header.Set("Content-Type", artifactTestCT)
	resp, err := h.Client().Do(r)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Fatal(resp.Status)
	}
	var ack struct {
		ID string `json:"message_id"`
	}
	decodeResponse(t, artifactPost(f, body, 200), &ack)
	artifactPost(f, prefix+a+b+"!"+artifactTestEnd, 409)
	artifactPost(f, prefix+b+a+artifactTestEnd, 409)
	f.publish(p, 409)
	var page historyPage
	decodeResponse(t, f.req("GET", f.root+"/messages?history=timeline", f.peer.Token, nil, 200), &page)
	msgs := page.Messages
	if len(msgs) != 4 || msgs[2].ID != ack.ID || *msgs[2].Text != p["text"] || msgs[2].ReplyMarkup == nil || msgs[1].File.Name != "diagram.png" || msgs[0].File.Name != "notes.txt" || !validID(msgs[1].BatchID) || msgs[1].BatchID != msgs[0].BatchID {
		t.Fatalf("unexpected ordered batch: %+v", msgs)
	}
	for _, m := range msgs[:3] {
		if !m.Agent || m.IsCurrentDevice || m.SenderName != "Agent" {
			t.Fatalf("not agent-attributed: %+v", m)
		}
	}
	for i, want := range []string{"notes", "\x89PNG\x00original"} {
		m := msgs[i]
		url := f.root + "/files/" + m.ID
		got := f.req("GET", url, f.peer.Token, nil, 200)
		if got.Body.String() != want || got.Header().Get("Content-Type") != m.File.MediaType {
			t.Fatal("did not download original", m.File.Name)
		}
		f.req("GET", url, "", nil, 401)
		f.req("GET", url, f.token, nil, 403)
		f.req("GET", "/api/v1/files/"+m.ID, f.peer.Token, nil, 404)
		f.menu(m.ID, 0, aiTestChoices, 409) // only the representative can host a menu
	}
	artifactDisk(t, f, 2)
	f.req("DELETE", f.root+"/messages/"+msgs[0].ID, f.peer.Token, nil, 200)
	artifactPost(f, body, 409)
	artifactDisk(t, f, 1)
	if artifactPoll(f) != nil || f.receipt(p["id"].(string)) != "completed" {
		t.Fatal("uncertain response reran a settled job")
	}
}

func TestAIArtifactsFileOnlyAndMenu(t *testing.T) {
	f, p := artifactJob(t, "")
	p["inline_keyboard"] = aiTestChoices
	body := artifactPrefix(t, p) + artifactHeader("empty.txt", "text/plain") + artifactTestEnd
	var ack struct {
		ID string `json:"message_id"`
	}
	decodeResponse(t, artifactPost(f, body, 200), &ack)
	msgs := f.history()
	if len(msgs) != 2 || msgs[0].ID != ack.ID || msgs[0].File.Size != 0 || !msgs[0].Agent || msgs[0].ReplyMarkup == nil {
		t.Fatal("artifact-only result created phantom text or lost its keyboard")
	}
	f.req("PUT", f.root+"/messages/"+ack.ID+"/text", f.peer.Token, map[string]any{"text": "replace", "expected_edit_sequence": 0}, 400)
	cb := msgs[0].ReplyMarkup.Keyboard[0][1].Callback
	f.req("POST", f.root+"/interactions", f.owner.Token, f.input("action", cb), 201)
	m := f.history()[1]
	if m.ID != ack.ID || m.EditSequence == 0 || m.ReplyMarkup != nil || !m.Agent {
		t.Fatalf("file menu was not consumed: %+v", m)
	}
	if r := f.req("GET", f.root+"/files/"+m.ID, f.peer.Token, nil, 200); r.Body.Len() != 0 {
		t.Fatal("content of empty artifact changed")
	}
	artifactDisk(t, f, 1)
}

type artifactCountReader struct {
	r io.Reader
	n int64
}

func (c *artifactCountReader) Read(b []byte) (int, error) {
	n, err := c.r.Read(b)
	c.n += int64(n)
	return n, err
}
func TestAIArtifactsBoundedPreflight(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	f.submit("prompt", "legacy")
	p := f.resultBody(f.claim(false, 200), "x")
	for _, tc := range []struct {
		name, token, prefix string
		want                int
		cap                 int64
	}{
		{"no bearer", "", "x", 401, 0}, {"device bearer", f.peer.Token, "x", 403, 0},
		{"legacy client", f.token, artifactPrefix(t, p) + artifactHeader("x", "text/plain"), 409, 4096},
		{"oversize preamble", f.token, strings.Repeat("ignored\r\n", aiArtifactHeaderLimit/4), 413, aiArtifactHeaderLimit},
	} {
		t.Run(tc.name, func(t *testing.T) {
			read := &artifactCountReader{r: io.MultiReader(strings.NewReader(tc.prefix), io.LimitReader(zeroReader{}, 2<<20))}
			w := artifactRequest(t.Context(), f, tc.token, read)
			assertStatus(t, w, tc.want)
			if read.n > tc.cap {
				t.Fatalf("read %d bytes before grant, cap %d", read.n, tc.cap)
			}
			artifactDisk(t, f, 0)
		})
	}
}

func TestAIArtifactsRequireExactTurnLease(t *testing.T) {
	f, p := artifactJob(t, "out")
	refuse := func(p map[string]any, token string, status int, maxBytes int64) {
		t.Helper()
		// An unbounded tail: failure must be decided before staging/reading it.
		r := &artifactCountReader{r: io.MultiReader(strings.NewReader(artifactPrefix(t, p)+artifactHeader("x.bin", "application/octet-stream")), zeroReader{})}
		assertStatus(t, artifactRequest(t.Context(), f, token, r), status)
		if r.n > maxBytes {
			t.Fatalf("refusal read %d bytes (max %d)", r.n, maxBytes)
		}
		artifactDisk(t, f, 0)
	}
	for _, k := range []string{"client_id", "generation", "id", "lease"} {
		was := p[k]
		p[k] = testAIID(t)
		refuse(p, f.token, 409, 4096)
		p[k] = was
	}
	for _, scope := range []string{"read", "read_write"} {
		var tok issuedIntegration
		decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]string{"name": "content", "scope": scope}, 201), &tok)
		refuse(p, tok.Token, 403, 0)
	}
	p["inline_keyboard"] = aiKeyboard{{{Text: "elevate", Command: "/stop"}}}
	refuse(p, f.token, 400, 4096)
	delete(p, "inline_keyboard")
	p["error"] = true
	refuse(p, f.token, 400, 4096)
	delete(p, "error")
	f.submit("command", "/status")
	ctrl := artifactPoll(f)
	if ctrl == nil || ctrl.Kind != "command" {
		t.Fatal("expected control job")
	}
	refuse(f.resultBody(ctrl, "x"), f.token, 409, 4096)
	if f.receipt(p["id"].(string)) != "claimed" || len(f.history()) != 2 {
		t.Fatal("denial settled job or published content")
	}
}

func TestAIArtifactsDenyResolvedActionButAllowTextResult(t *testing.T) {
	f, p := artifactJob(t, "choose a follow-up")
	p["inline_keyboard"] = aiTestChoices
	f.publish(p, 200)
	callback := f.history()[0].ReplyMarkup.Keyboard[0][0].Callback
	f.submit("action", callback)
	action := artifactPoll(f)
	if action == nil || action.Kind != "action" || action.Text != aiTestChoices[0][0].Prompt {
		t.Fatal("did not lease resolved action", action)
	}
	f.req("POST", aiCheckAttachmentPath, f.token, f.leaseRequest(action), 409)
	p = f.resultBody(action, "ordinary action result")
	artifactPost(f, artifactPrefix(t, p)+artifactHeader("not-granted.txt", "text/plain")+"file"+artifactTestEnd, 409)
	artifactDisk(t, f, 0)
	if f.receipt(action.ID) != "claimed" {
		t.Fatal("refused artifact settled action")
	}
	id := f.publish(p, 200)
	if m := f.history()[0]; m.ID != id || !m.Agent || m.Text == nil || *m.Text != "ordinary action result" {
		t.Fatal("missing JSON action reply", m)
	}
}

func TestAIArtifactsRejectInvalidFormAndRollback(t *testing.T) {
	f, p := artifactJob(t, "result")
	prefix := artifactPrefix(t, p)
	a := artifactHeader("x", "application/octet-stream") + "x"
	for _, tc := range []struct {
		name, body string
		want       int
	}{
		{"no files", prefix + artifactTestEnd, 400}, {"wrong order", strings.TrimPrefix(a, "\r\n") + artifactTestEnd, 400},
		{"unsafe filename", prefix + artifactHeader("../bad", "text/plain") + artifactTestEnd, 400},
		{"reserved device name", prefix + artifactHeader("LPT2.log", "text/plain") + artifactTestEnd, 400},
		{"bad media", prefix + artifactHeader("safe", "invalid") + artifactTestEnd, 400},
		{"extra field", prefix + a + "\r\n--cut\r\nContent-Disposition: form-data; name=x\r\n\r\nx" + artifactTestEnd, 400},
		{"truncated", prefix + a + "\r\n--cut\r\nContent-Disposition: form-data", 400},
		{"no end", prefix + a, 400}, {"too many", prefix + strings.Repeat(a, 17) + artifactTestEnd, 413},
		{"duplicate JSON key", strings.Replace(prefix, `"lease":`, `"lease":"bad","lease":`, 1) + a + artifactTestEnd, 400},
	} {
		t.Run(tc.name, func(t *testing.T) { artifactPost(f, tc.body, tc.want); artifactDisk(t, f, 0) })
	}
	// Fail late, after both .blob links have been installed. The text, files,
	// job receipt and menu must roll back as one, with no leftover disk names.
	if _, err := f.store.db.Exec(`CREATE TRIGGER fixture_reject_reply BEFORE INSERT ON ai_replies BEGIN SELECT RAISE(ABORT,'fixture'); END`); err != nil {
		t.Fatal(err)
	}
	artifactPost(f, artifactPrefix(t, p)+a+a+artifactTestEnd, 500)
	if len(f.history()) != 1 || f.receipt(p["id"].(string)) != "claimed" {
		t.Fatal("refusal partially settled job")
	}
	artifactDisk(t, f, 0)
	if _, err := f.store.db.Exec(`DROP TRIGGER fixture_reject_reply`); err != nil {
		t.Fatal(err)
	}
	artifactPost(f, artifactPrefix(t, p)+a+artifactTestEnd, 200)
}

// Delay the remaining bytes until an independent request has revoked custody.
// Running the hook synchronously also proves the writer lock is not held over
// multipart IO. Only the small prefix + part headers are available up front.
type artifactHook struct{ run func() }

func (h artifactHook) Read([]byte) (int, error) { h.run(); return 0, io.EOF }
func TestAIArtifactsInFlightFence(t *testing.T) {
	for _, mode := range []string{"source", "revoke", "missing input blob", "cancel", "timeout"} {
		t.Run(mode, func(t *testing.T) {
			f := newJobsFixture(t)
			artifactPoll(f)
			q := f.input("prompt", "input")
			var file string
			if mode == "missing input blob" {
				m := catalogFile(t, f.store, f.owner.Device, f.settings.TimelineID, "input bytes")
				file = m.ID
				q["file_ids"] = []string{file}
			}
			f.req("POST", f.root+"/interactions", f.owner.Token, q, 201)
			job := artifactPoll(f)
			p := f.resultBody(job, "late")
			source := f.history()[0].ID
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			want := 409
			first := artifactPrefix(t, p) + artifactHeader("first", "text/plain") + "a" + artifactHeader("second", "text/plain") + strings.Repeat("b", 8192)
			hook := artifactHook{func() {
				var slots int
				if err := f.store.db.QueryRow(`SELECT count(*) FROM ai_artifact_intake`).Scan(&slots); err != nil || slots != 1 {
					t.Fatalf("not in artifact intake: %d, %v", slots, err)
				}
				artifactPost(f, artifactPrefix(t, p)+artifactHeader("race", "text/plain")+artifactTestEnd, 429)
				switch mode {
				case "source":
					f.req("DELETE", f.root+"/messages/"+source, f.peer.Token, nil, 200)
				case "revoke":
					f.req("DELETE", integrationSettingsPath+"/"+f.grant, f.owner.Token, nil, 204)
					want = 401
				case "missing input blob":
					if err := os.Remove(filepath.Join(f.store.blobsDir, file+".blob")); err != nil {
						t.Fatal(err)
					}
				case "cancel":
					cancel()
					want = 500
				case "timeout":
					if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
						t.Fatal(err)
					}
				}
			}}
			w := artifactRequest(ctx, f, f.token, io.MultiReader(strings.NewReader(first), hook, strings.NewReader(artifactTestEnd)))
			assertStatus(t, w, want)
			artifactDisk(t, f, 0)
			for _, m := range f.history() {
				if m.Agent {
					t.Fatal("published stale bytes or text")
				}
			}
			if mode == "missing input blob" {
				f.publish(p, 409)
			}
			if (mode == "source" || mode == "revoke" || mode == "timeout") && f.receipt(job.ID) != "unknown" {
				t.Fatal("lost in-flight custody was not unknown")
			}
		})
	}
}

// Restart must resolve either side of the cross-filesystem/SQLite commit
// boundary. Preserve an acknowledged blob, unlink our uncommitted link, and
// never unlink a colliding name which does NOT refer to our staged inode.
func TestAIArtifactsRestartReconcilesOnlyOwnedLinks(t *testing.T) {
	f, p := artifactJob(t, "")
	artifactPost(f, artifactPrefix(t, p)+artifactHeader("committed.txt", "text/plain")+"settled"+artifactTestEnd, 200)
	committed := f.history()[0].ID
	ticket := testAIID(t)
	if _, err := f.store.db.Exec(`INSERT INTO ai_artifact_intake VALUES(1,?,?)`, ticket, f.settings.Revision); err != nil {
		t.Fatal(err)
	}
	dir, err := f.store.openArtifactDir(t.Context(), ticket)
	if err != nil {
		t.Fatal(err)
	}
	path := func(id string) string { return filepath.Join(f.store.blobsDir, id+".blob") }
	if err := os.Link(path(committed), filepath.Join(dir, committed)); err != nil {
		t.Fatal(err)
	}
	orphan, unrelated := testAIID(t), testAIID(t)
	for _, id := range []string{orphan, unrelated} {
		if err := os.WriteFile(filepath.Join(dir, id), []byte("stage"), 0600); err != nil {
			t.Fatal(err)
		}
	}
	if err := os.Link(filepath.Join(dir, orphan), path(orphan)); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path(unrelated), []byte("different inode"), 0600); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(t.Context(), filepath.Dir(f.store.blobsDir))
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	f.store, f.h = reopened, NewHandler(reopened, HandlerOptions{})
	artifactDisk(t, f, 2)
	if _, err := os.Lstat(path(orphan)); !os.IsNotExist(err) {
		t.Fatal("uncommitted link retained", err)
	}
	if r := f.req("GET", f.root+"/files/"+committed, f.peer.Token, nil, 200); r.Body.String() != "settled" {
		t.Fatal("lost settled bytes")
	}
	if raw, err := os.ReadFile(path(unrelated)); err != nil || string(raw) != "different inode" {
		t.Fatal("damaged unrelated file", err)
	}
}

func TestAIArtifactsByteLimits(t *testing.T) {
	f, p := artifactJob(t, "")
	prefix := artifactPrefix(t, p)
	head := artifactHeader("x.bin", "application/octet-stream")
	for _, tc := range []struct {
		sizes []int64
		want  int
	}{{[]int64{aiMediaMaxFileBytes + 1}, 413}, {[]int64{32 << 20, (32 << 20) + 1}, 413}, {[]int64{aiMediaMaxFileBytes, aiMediaMaxTotalBytes - aiMediaMaxFileBytes}, 200}} {
		t.Run(fmt.Sprint(tc.sizes), func(t *testing.T) {
			// Multiple large uploads can outlast the 15-second heartbeat under -race.
			// Keep the connector alive between uploads, as a real connector does.
			f.req("POST", "/api/v1/ai/claim", f.token, map[string]any{
				"client_id": f.client, "busy": true, "controls_version": 2, "media_version": 1,
			}, 200)
			parts := []io.Reader{strings.NewReader(prefix)}
			for _, size := range tc.sizes {
				parts = append(parts, strings.NewReader(head), io.LimitReader(zeroReader{}, size))
			}
			parts = append(parts, strings.NewReader(artifactTestEnd))
			w := artifactRequest(t.Context(), f, f.token, io.MultiReader(parts...))
			assertStatus(t, w, tc.want)
			if tc.want != 200 {
				artifactDisk(t, f, 0)
			} else {
				artifactDisk(t, f, 2)
			}
		})
	}
}
