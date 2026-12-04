package ferry

import (
	"bytes"
	"encoding/json"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"net/textproto"
	"strings"
	"testing"
)

type replyFixture struct {
	t           *testing.T
	h           http.Handler
	store       *Store
	owner, peer claimResponse
	root        string
}

func newReplyFixture(t *testing.T) *replyFixture {
	t.Helper()
	h, store := newRawTestApp(t, false)
	f := &replyFixture{t: t, h: h, store: store, owner: joinTestDevice(t, h, "Owner"), peer: joinTestDevice(t, h, "Peer")}
	timeline := catalogCreate(t, h, f.owner.Token, "Quoted messages")
	f.root = catalogPath + "/" + timeline.ID
	return f
}

func replyTestID(t *testing.T) string {
	t.Helper()
	id, err := newID()
	if err != nil {
		t.Fatal(err)
	}
	return id
}

func (f *replyFixture) req(method, path, token string, body any, want int) *httptest.ResponseRecorder {
	f.t.Helper()
	text := ""
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			f.t.Fatal(err)
		}
		text = string(raw)
	}
	w := authenticatedRequest(f.t, f.h, method, path, text, token)
	assertStatus(f.t, w, want)
	return w
}

func replyByID(t *testing.T, messages []Message, id string) Message {
	t.Helper()
	for _, m := range messages {
		if m.ID == id {
			return m
		}
	}
	t.Fatalf("message %s missing", id)
	return Message{}
}

func TestReplyToInOrdinaryTimeline(t *testing.T) {
	f := newReplyFixture(t)
	var original, file, reply Message
	decodeResponse(t, f.req("POST", "/api/v1/messages/text", f.peer.Token, map[string]any{"text": "Oi\nsecond line"}, 201), &original)
	decodeResponse(t, replyMultipartRequest(t, f, "notes.pdf", "application/pdf"), &file)

	r := f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "Consegue ver?", "reply_to": original.ID}, 201)
	decodeResponse(t, r, &reply)
	if reply.ReplyTo == nil || !reply.ReplyTo.Available || reply.ReplyTo.ID != original.ID || reply.ReplyTo.Sequence != original.Sequence ||
		reply.ReplyTo.SenderName != "Peer" || reply.ReplyTo.Kind != KindText || reply.ReplyTo.Text == nil || *reply.ReplyTo.Text != "Oi\nsecond line" ||
		reply.ReplyTo.File != nil || *reply.Text != "Consegue ver?" {
		t.Fatalf("created reply = %#v %#v", reply, reply.ReplyTo)
	}
	var toFile Message
	decodeResponse(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "about the file", "reply_to": file.ID, "expires_in": 60}, 201), &toFile)
	if toFile.ReplyTo == nil || toFile.ReplyTo.File == nil || toFile.ReplyTo.File.Name != "notes.pdf" || toFile.ReplyTo.File.MediaType != "application/pdf" ||
		toFile.ReplyTo.Text != nil || toFile.ExpiresAt == "" {
		t.Fatalf("file reply = %#v", toFile.ReplyTo)
	}
	// Plain messages carry no field, so older clients see an unchanged shape.
	var plain Message
	decodeResponse(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "plain"}, 201), &plain)
	if plain.ReplyTo != nil {
		t.Fatal("plain message has reply_to")
	}

	// Feeds: the legacy cursor feed and the history feed both resolve it.
	var list struct{ Messages []Message }
	decodeResponse(t, f.req("GET", "/api/v1/messages?after=0&limit=100&after_retraction=0&after_edit=0", f.owner.Token, nil, 200), &list)
	if got := replyByID(t, list.Messages, reply.ID); got.ReplyTo == nil || !got.ReplyTo.Available {
		t.Fatalf("cursor feed reply = %#v", got.ReplyTo)
	}
	var page historyPage
	decodeResponse(t, f.req("GET", "/api/v1/messages?history=timeline", f.owner.Token, nil, 200), &page)
	if got := replyByID(t, page.Messages, reply.ID); got.ReplyTo == nil || got.ReplyTo.Sequence != original.Sequence {
		t.Fatalf("history reply = %#v", got.ReplyTo)
	}

	var legacy struct{ Messages []map[string]any }
	decodeResponse(t, f.req("GET", "/api/v1/messages", f.owner.Token, nil, 200), &legacy)
	for _, row := range legacy.Messages {
		if _, present := row["reply_to"]; present {
			t.Fatal("legacy feed exposed reply metadata")
		}
	}
	if err := f.store.setDeviceName(t.Context(), f.peer.Device.ID, "Shared peer"); err != nil {
		t.Fatal(err)
	}
	changed := strings.Repeat("🚢", 301)
	if _, err := f.store.EditText(t.Context(), f.peer.Device.ID, original.ID, changed, 0); err != nil {
		t.Fatal(err)
	}
	decodeResponse(t, f.req("GET", "/api/v1/messages?history=timeline", f.owner.Token, nil, 200), &page)
	quoted := replyByID(t, page.Messages, reply.ID).ReplyTo
	if quoted == nil || quoted.SenderDisplayName != "Shared peer" || quoted.SenderName != "Peer" || quoted.Text == nil ||
		*quoted.Text != strings.Repeat("🚢", 300) {
		t.Fatalf("quote did not resolve bounded current text/profile: %#v", quoted)
	}

	// Validation: unknown, malformed, other timeline, wrong types.
	missing := replyTestID(t)
	if code := errorCode(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": missing}, 409)); code != "reply_unavailable" {
		t.Fatalf("missing original code = %s", code)
	}
	for _, bad := range []any{"", "ABC", 7, nil, strings.Repeat("g", 32)} {
		f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": bad}, 400)
	}
	var named Message
	decodeResponse(t, f.req("POST", f.root+"/messages/text", f.owner.Token, map[string]any{"text": "in the named room"}, 201), &named)
	f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": named.ID}, 409)
	f.req("POST", f.root+"/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": original.ID}, 409)

	// Integration tokens: read_write may reply like it may send; read may not.
	var writer, reader issuedIntegration
	decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]any{"name": "w", "scope": "read_write"}, 201), &writer)
	decodeResponse(t, f.req("POST", integrationSettingsPath, f.owner.Token, map[string]any{"name": "r", "scope": "read"}, 201), &reader)
	f.req("POST", "/api/v1/messages/text", writer.Token, map[string]any{"text": "bot reply", "reply_to": original.ID}, 201)
	f.req("POST", "/api/v1/messages/text", writer.Token, map[string]any{"text": "bot reply", "reply_to": missing}, 409)
	if r := authenticatedRequest(t, f.h, "POST", "/api/v1/messages/text", `{"text":"x","reply_to":"`+original.ID+`"}`, reader.Token); r.Code < 400 || r.Code >= 500 {
		t.Fatalf("read token reply status = %d", r.Code)
	}

	// Recall of the original: the reply stays, its quote becomes unavailable.
	f.req("DELETE", "/api/v1/messages/"+original.ID, f.peer.Token, nil, 200)
	decodeResponse(t, f.req("GET", "/api/v1/messages?history=timeline", f.owner.Token, nil, 200), &page)
	got := replyByID(t, page.Messages, reply.ID)
	raw, _ := json.Marshal(got.ReplyTo)
	if string(raw) != `{"id":"`+original.ID+`","available":false}` {
		t.Fatalf("recalled original projection = %s", raw)
	}
	f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "late", "reply_to": original.ID}, 409)
	// Search results carry the same projection.
	var found historyPage
	decodeResponse(t, f.req("GET", "/api/v1/search?q=Consegue", f.owner.Token, nil, 200), &found)
	if len(found.Messages) != 1 || found.Messages[0].ReplyTo == nil || found.Messages[0].ReplyTo.Available {
		t.Fatalf("search reply = %#v", found.Messages)
	}
}

func replyMultipartRequest(t *testing.T, f *replyFixture, name, mediaType string) *httptest.ResponseRecorder {
	t.Helper()
	return replyUploadInBatch(t, f, "/api/v1/messages/file", "", name, mediaType)
}

// One file of an explicit send (batch) by the peer; an empty batch is a lone file.
func replyUploadInBatch(t *testing.T, f *replyFixture, path, batch, name, mediaType string) *httptest.ResponseRecorder {
	t.Helper()
	var body bytes.Buffer
	writer := multipart.NewWriter(&body)
	header := textproto.MIMEHeader{}
	header.Set("Content-Disposition", `form-data; name="file"; filename="`+name+`"`)
	header.Set("Content-Type", mediaType)
	part, err := writer.CreatePart(header)
	if err == nil {
		_, err = part.Write([]byte("pdf bytes"))
	}
	if err == nil {
		err = writer.Close()
	}
	if err != nil {
		t.Fatal(err)
	}
	r := httptest.NewRequest("POST", "http://127.0.0.1"+path, &body)
	r.Header.Set("Content-Type", writer.FormDataContentType())
	if batch != "" {
		r.Header.Set("X-Ferry-Batch-ID", batch)
	}
	r.Header.Set("Authorization", "Bearer "+f.peer.Token)
	w := httptest.NewRecorder()
	f.h.ServeHTTP(w, r)
	if w.Code != 201 {
		t.Fatalf("upload status = %d: %s", w.Code, w.Body.String())
	}
	return w
}

func TestReplyToGroupQuotesTheWholeSend(t *testing.T) {
	f := newReplyFixture(t)
	batch := replyTestID(t)
	var files [3]Message
	for i, name := range []string{"a.mp3", "b.mp3", "c.mp3"} {
		decodeResponse(t, replyUploadInBatch(t, f, "/api/v1/messages/file", batch, name, "audio/mpeg"), &files[i])
	}
	var lone Message
	decodeResponse(t, replyMultipartRequest(t, f, "lone.pdf", "application/pdf"), &lone)

	var group, single Message
	decodeResponse(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "all three", "reply_to": files[0].ID, "reply_to_group": true}, 201), &group)
	if r := group.ReplyTo; r == nil || !r.Available || r.ID != files[0].ID || r.GroupCount != 3 || r.File == nil || r.File.Name != "a.mp3" {
		t.Fatalf("group reply = %#v", group.ReplyTo)
	}
	// A reply to one file of the send stays a reply to that file.
	decodeResponse(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "just a", "reply_to": files[0].ID, "reply_to_group": false}, 201), &single)
	if single.ReplyTo == nil || single.ReplyTo.GroupCount != 0 {
		t.Fatalf("single reply = %#v", single.ReplyTo)
	}
	if code := errorCode(t, f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": lone.ID, "reply_to_group": true}, 409)); code != "reply_unavailable" {
		t.Fatalf("lone file group reply code = %s", code)
	}
	for _, bad := range []map[string]any{{"text": "x", "reply_to_group": true}, {"text": "x", "reply_to": files[0].ID, "reply_to_group": 1}, {"text": "x", "reply_to": files[0].ID, "reply_to_group": nil}} {
		f.req("POST", "/api/v1/messages/text", f.owner.Token, bad, 400)
	}

	count := func() *ReplyRef {
		var page historyPage
		decodeResponse(t, f.req("GET", "/api/v1/messages?history=timeline", f.owner.Token, nil, 200), &page)
		return replyByID(t, page.Messages, group.ID).ReplyTo
	}
	// The count follows the send; below two the group is gone, and new group replies are refused.
	f.req("DELETE", "/api/v1/messages/"+files[2].ID, f.peer.Token, nil, 200)
	if r := count(); r.GroupCount != 2 {
		t.Fatalf("after one recall = %#v", r)
	}
	f.req("DELETE", "/api/v1/messages/"+files[1].ID, f.peer.Token, nil, 200)
	if r := count(); !r.Available || r.GroupCount != 1 {
		t.Fatalf("dissolved group = %#v", r)
	}
	f.req("POST", "/api/v1/messages/text", f.owner.Token, map[string]any{"text": "x", "reply_to": files[0].ID, "reply_to_group": true}, 409)
	f.req("DELETE", "/api/v1/messages/"+files[0].ID, f.peer.Token, nil, 200)
	if raw, _ := json.Marshal(count()); string(raw) != `{"id":"`+files[0].ID+`","available":false}` {
		t.Fatalf("recalled first file = %s", raw)
	}
}

// Exercise SQLite's plan for the actual correlated group count, whose cost
// otherwise grows with every message in the timeline for each quoted group.
func TestReplyGroupCountUsesTimelineBatchIndex(t *testing.T) {
	store := openTestStore(t)
	rows, err := store.db.Query(`EXPLAIN QUERY PLAN SELECT `+replyGroupCount+` FROM messages q WHERE q.id = ?`, replyTestID(t))
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var plan []string
	for rows.Next() {
		var id, parent, unused int
		var detail string
		if err := rows.Scan(&id, &parent, &unused, &detail); err != nil {
			t.Fatal(err)
		}
		plan = append(plan, detail)
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	if joined := strings.Join(plan, "; "); !strings.Contains(joined, "messages_live_batch (timeline_id=? AND batch_id=?)") {
		t.Fatalf("unbounded group count plan = %s", joined)
	}
}
