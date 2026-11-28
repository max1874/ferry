package ferry

import (
	"bytes"
	"encoding/json"
	"maps"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

const aiReadAttachmentPath = "/api/v1/ai/attachment"
const aiCheckAttachmentPath = aiReadAttachmentPath + "/check"

func (f *aiFixture) mediaPoll(fields map[string]any, headers []string, want int) aiClaimValue {
	f.t.Helper()
	body := map[string]any{"client_id": f.client, "busy": false, "controls_version": 2}
	maps.Copy(body, fields)
	raw, err := json.Marshal(body)
	if err != nil {
		f.t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/ai/claim", bytes.NewReader(raw))
	r.Header.Set("Authorization", "Bearer "+f.token)
	r.Header.Set("Content-Type", "application/json")
	for _, header := range headers {
		r.Header.Add("X-Ferry-AI-Media", header)
	}
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, r)
	assertStatus(f.t, w, want)
	var v aiClaimValue
	if want == 200 {
		decodeResponse(f.t, w, &v)
	}
	return v
}

func (f *aiFixture) mediaStart() {
	f.t.Helper()
	if c := f.mediaPoll(nil, []string{"1"}, 200); c.MediaVersion != 1 || c.Generation != f.settings.Revision || c.Job != nil {
		f.t.Fatal("invalid media activation", c)
	}
}
func (f *aiFixture) mediaClaim() *aiJob {
	f.t.Helper()
	c := f.mediaPoll(map[string]any{"media_version": 1}, nil, 200)
	if c.MediaVersion != 1 || c.Generation != f.settings.Revision {
		f.t.Fatal("unconfirmed media claim")
	}
	return c.Job
}
func (f *aiFixture) mediaFile(root, token, batch, data string) Message {
	f.t.Helper()
	req := httptest.NewRequest("POST", "http://127.0.0.1"+root+"/messages/file", strings.NewReader(uploadHeader+data+"\r\n--test--\r\n"))
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "multipart/form-data; boundary=test")
	if batch != "" {
		req.Header.Set("X-Ferry-Batch-ID", batch)
	}
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, req)
	assertStatus(f.t, w, 201)
	var m Message
	decodeResponse(f.t, w, &m)
	return m
}
func (f *aiFixture) mediaInput(text string, files ...string) map[string]any {
	q := f.input("prompt", text)
	q["file_ids"] = files
	return q
}
func (f *aiFixture) leaseRequest(job *aiJob) map[string]any {
	f.t.Helper()
	p := f.resultBody(job, "")
	delete(p, "text")
	return p
}
func (f *aiFixture) fileRequest(job *aiJob, file string) map[string]any {
	f.t.Helper()
	p := f.leaseRequest(job)
	p["file_id"] = file
	return p
}

func TestAIMediaNegotiation(t *testing.T) {
	for _, v := range []int{1, 2} {
		f := newJobsFixture(t)
		c := f.mediaPoll(map[string]any{"controls_version": v}, nil, 200)
		if c.MediaVersion != 0 {
			t.Fatal("legacy activation advertised media")
		}
		file := f.mediaFile(f.root, f.owner.Token, "", "data")
		w := f.req("POST", f.root+"/interactions", f.owner.Token, f.mediaInput("don't run alone", file.ID), 409)
		if errorCode(t, w) != "ai_media_unavailable" || len(f.history()) != 1 {
			t.Fatal("media downgrade published partial text")
		}
		f.mediaPoll(nil, []string{"1"}, 409) // same client cannot change its activation
		if strings.Contains(f.req("GET", localAIPath, f.owner.Token, nil, 200).Body.String(), "media_version") {
			t.Fatal("legacy settings disclose media support")
		}
	}
	f := newJobsFixture(t)
	for _, h := range [][]string{{""}, {"0"}, {"1, 1"}, {"1", "1"}, {"01"}} {
		f.mediaPoll(nil, h, 400)
	}
	for _, v := range []any{nil, 0, 2, "1", true} {
		f.mediaPoll(map[string]any{"media_version": v}, []string{"1"}, 400)
	}
	f.mediaPoll(map[string]any{"controls_version": 1}, []string{"1"}, 400)
	f.mediaStart()
	if c := f.mediaPoll(map[string]any{"media_version": 1}, []string{"1"}, 200); c.MediaVersion != 1 {
		t.Fatal("matching header and body must agree")
	}
	if st := aiTestStatus(t, f.h, f.owner.Token); !st.Online || st.MediaVersion != 1 {
		t.Fatal("online settings lack capability")
	}
	file := f.mediaFile(f.root, f.owner.Token, "", "data")
	q := f.mediaInput("don't run alone", file.ID)
	f.req("POST", f.root+"/interactions", f.owner.Token, q, 201)
	f.mediaPoll(nil, nil, 409)
	if f.receipt(q["id"].(string)) != "queued" {
		t.Fatal("downgrade dispatched")
	}
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(f.req("GET", localAIPath, f.owner.Token, nil, 200).Body.String(), "media_version") {
		t.Fatal("expired settings retained capability")
	}
	f.client = testAIID(t)
	f.start()
	if f.claim(false, 200) != nil || f.receipt(q["id"].(string)) != "cancelled" {
		t.Fatal("old connector inherited media")
	}
}

func TestAIMediaScopeOrderAndBytes(t *testing.T) {
	f := newJobsFixture(t)
	f.mediaStart()
	batch := testAIID(t)
	a := f.mediaFile(f.root, f.peer.Token, batch, "\x00first\xff")
	b := f.mediaFile(f.root, f.peer.Token, batch, "second data")
	unselected := f.mediaFile(f.root, f.peer.Token, batch, "not selected")
	otherOwner := f.mediaFile(f.root, f.owner.Token, batch, "wrong device")
	otherRoom := f.mediaFile("/api/v1", f.peer.Token, batch, "wrong timeline")
	text := f.req("POST", f.root+"/messages/text", f.peer.Token, map[string]string{"text": "not a file"}, 201)
	var textRow Message
	decodeResponse(t, text, &textRow)
	if c := f.mediaClaim(); c != nil {
		t.Fatal("ordinary uploads invoked AI")
	}
	path := f.root + "/interactions"
	for _, bad := range []string{otherOwner.ID, otherRoom.ID, textRow.ID, testAIID(t), a.BatchID} {
		q := f.mediaInput("not a partial turn", a.ID, bad)
		f.req("POST", path, f.peer.Token, q, 409)
		f.req("GET", path+"/"+q["id"].(string), f.peer.Token, nil, 404)
	}
	if len(f.history()) != 5 {
		t.Fatal("failed media admission left a caption")
	}
	// Neither an unattributed legacy upload nor durable agent provenance
	// conveys user ownership, even if the other fields resemble user uploads.
	ctx := withTimeline(t.Context(), f.settings.TimelineID)
	legacy, err := f.store.CreateFile(ctx, f.peer.Device.Name, "legacy.bin", "application/octet-stream", strings.NewReader("legacy"))
	if err != nil {
		t.Fatal(err)
	}
	f.req("POST", path, f.peer.Token, f.mediaInput("", legacy.ID), 409)
	if _, err := f.store.db.Exec(`INSERT INTO ai_artifact_messages(message,job) VALUES(?,?)`, otherOwner.ID, testAIID(t)); err != nil {
		t.Fatal(err)
	}
	f.req("POST", path, f.owner.Token, f.mediaInput("", otherOwner.ID), 409)
	for _, bad := range []any{nil, []string{}, []string{"../foo"}, []string{a.ID, a.ID}, []any{nil}} {
		q := f.mediaInput("valid caption")
		q["file_ids"] = bad
		f.req("POST", path, f.peer.Token, q, 400)
	}
	for _, q := range []map[string]any{f.input("action", testAIID(t)), f.input("command", "/help")} {
		q["file_ids"] = []string{a.ID}
		f.req("POST", path, f.peer.Token, q, 400)
	}
	q := f.mediaInput("", b.ID, a.ID)
	f.req("POST", path, f.peer.Token, q, 201)
	f.req("POST", path, f.peer.Token, q, 200)
	reordered := maps.Clone(q)
	reordered["file_ids"] = []string{a.ID, b.ID}
	f.req("POST", path, f.peer.Token, reordered, 409)
	// Same originals, distinct deliberate send: separate receipt, not an extension of this lease.
	q2 := f.mediaInput("caption", unselected.ID)
	f.req("POST", path, f.peer.Token, q2, 201)
	job := f.mediaClaim()
	if job == nil || job.ID != q["id"] || job.Text != "" || !reflect.DeepEqual(job.Attachments, []aiAttachmentInfo{{b.ID, "test.bin", "application/octet-stream", 11}, {a.ID, "test.bin", "application/octet-stream", 7}}) {
		t.Fatalf("wrong leased set: %+v", job)
	}
	for i, expected := range []string{"second data", "\x00first\xff"} {
		w := f.req("POST", aiReadAttachmentPath, f.token, f.fileRequest(job, job.Attachments[i].ID), 200)
		if w.Body.String() != expected || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("wrong bytes or cache policy")
		}
	}
	read := f.fileRequest(job, a.ID)
	for _, key := range []string{"client_id", "generation", "id", "lease", "file_id"} {
		bad := maps.Clone(read)
		bad[key] = testAIID(t)
		f.req("POST", aiReadAttachmentPath, f.token, bad, 409)
	}
	for _, id := range []string{unselected.ID, otherOwner.ID, otherRoom.ID, a.BatchID} {
		f.req("POST", aiReadAttachmentPath, f.token, f.fileRequest(job, id), 409)
	}
	f.req("GET", aiReadAttachmentPath, f.token, nil, 403)
	f.req("GET", f.root+"/files/"+a.ID, f.token, nil, 403)
	f.req("POST", aiReadAttachmentPath, f.peer.Token, read, 403)
	for _, scope := range []string{"read", "read_write"} {
		var generic issuedIntegration
		decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]string{"name": scope, "scope": scope}, 201), &generic)
		f.req("POST", aiReadAttachmentPath, generic.Token, read, 403)
		f.req("GET", f.root+"/files/"+a.ID, generic.Token, nil, 200)
	}
	f.publish(f.resultBody(job, "ok"), 200)
	f.req("POST", aiReadAttachmentPath, f.token, read, 409)
	second := f.mediaClaim()
	if second == nil || second.ID != q2["id"] || second.Text != "caption" || len(second.Attachments) != 1 || second.Attachments[0].ID != unselected.ID {
		t.Fatal("separate send conflated", second)
	}
	f.req("POST", aiReadAttachmentPath, f.token, f.fileRequest(second, a.ID), 409)
}

func TestAIMediaProcessingCheckIsNotALease(t *testing.T) {
	f := newJobsFixture(t)
	f.mediaStart()
	f.submit("prompt", "current prompt")
	job := f.mediaClaim()
	q := f.leaseRequest(job)
	// An older heartbeat is still fresh. Neither repeated processing checks
	// nor a refusal may advance it, or keep an expired activation alive.
	var heartbeat int64
	if err := f.store.db.QueryRow(`UPDATE ai_clients SET heartbeat=unixepoch()-5 WHERE client=? RETURNING heartbeat`, f.client).Scan(&heartbeat); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		w := f.req("POST", aiCheckAttachmentPath, f.token, q, 200)
		if strings.TrimSpace(w.Body.String()) != `{"authorized":true}` || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("unexpected processing check response", w.Body.String())
		}
	}
	catalogDBCount(t, f.store, 1, `SELECT count(*) FROM ai_clients WHERE client=? AND heartbeat=?`, f.client, heartbeat)
	f.req("GET", aiCheckAttachmentPath, f.token, nil, 403)
	f.req("POST", aiCheckAttachmentPath, f.owner.Token, q, 403)
	for _, scope := range []string{"read", "read_write"} {
		var tok issuedIntegration
		decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]string{"name": scope, "scope": scope}, 201), &tok)
		f.req("POST", aiCheckAttachmentPath, tok.Token, q, 403)
	}
	f.req("POST", aiCheckAttachmentPath, f.token, f.fileRequest(job, testAIID(t)), 400)
	for key := range q {
		bad := maps.Clone(q)
		delete(bad, key)
		f.req("POST", aiCheckAttachmentPath, f.token, bad, 400)
		bad[key] = testAIID(t)
		f.req("POST", aiCheckAttachmentPath, f.token, bad, 409)
	}
	queued := f.submit("prompt", "still waiting")
	bad := maps.Clone(q)
	bad["id"] = queued
	f.req("POST", aiCheckAttachmentPath, f.token, bad, 409)
	f.publish(f.resultBody(job, "done"), 200)
	f.req("POST", aiCheckAttachmentPath, f.token, q, 409)
	next := f.mediaClaim()
	if next == nil || next.ID != queued {
		t.Fatal("check consumed queued work")
	}
	q = f.leaseRequest(next)
	if _, err := f.store.db.Exec(`UPDATE ai_clients SET heartbeat=unixepoch()-60`); err != nil {
		t.Fatal(err)
	}
	f.req("POST", aiCheckAttachmentPath, f.token, q, 409)
	if f.receipt(next.ID) != "unknown" {
		t.Fatal("expired lease revived")
	}
	legacy := newControlFixture(t)
	legacy.submit("prompt", "no media negotiation")
	legacy.req("POST", aiCheckAttachmentPath, legacy.token, legacy.leaseRequest(legacy.pollV2(false).Job), 409)
}

func TestAIMediaLimitsAndMissingBlob(t *testing.T) {
	f := newJobsFixture(t)
	f.mediaStart()
	path := f.root + "/interactions"
	ids := make([]string, 17)
	for i := range ids {
		ids[i] = f.mediaFile(f.root, f.owner.Token, "", "").ID
	}
	f.req("POST", path, f.owner.Token, f.mediaInput("", ids...), 400)
	resize := func(id string, size int64) {
		t.Helper()
		if err := os.Truncate(filepath.Join(f.store.blobsDir, id+".blob"), size); err != nil {
			t.Fatal(err)
		}
		if _, err := f.store.db.Exec(`UPDATE messages SET file_size=? WHERE id=?`, size, id); err != nil {
			t.Fatal(err)
		}
	}
	// Sparse files exercise the real row and blob sizes without 64 MiB of fixture I/O.
	resize(ids[0], (50<<20)+1)
	f.req("POST", path, f.owner.Token, f.mediaInput("", ids[0]), 413)
	resize(ids[0], 50<<20)
	resize(ids[1], (14<<20)+1)
	f.req("POST", path, f.owner.Token, f.mediaInput("", ids[:16]...), 413)
	resize(ids[1], 14<<20)
	f.req("POST", path, f.owner.Token, f.mediaInput("", ids[:16]...), 201)
	if c := f.mediaClaim(); c == nil || len(c.Attachments) != 16 {
		t.Fatal("inclusive 50/64 MiB, 16-file boundaries failed")
	}
	if err := os.Remove(filepath.Join(f.store.blobsDir, ids[16]+".blob")); err != nil {
		t.Fatal(err)
	}
	f.req("POST", path, f.owner.Token, f.mediaInput("still not evidence", ids[16]), 409)
}
