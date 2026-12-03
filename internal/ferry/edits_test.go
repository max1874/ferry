package ferry

import (
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
)

func putEdit(t *testing.T, h http.Handler, device claimResponse, original Message, text string, expected int64) Message {
	t.Helper()
	r := authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+original.ID+"/text",
		fmt.Sprintf(`{"text":%q,"expected_edit_sequence":%d}`, text, expected), device.Token)
	assertStatus(t, r, 200)
	var m Message
	decodeResponse(t, r, &m)
	if m.Text == nil || *m.Text != text || m.EditedBy != device.Device.Name || m.EditSequence <= expected ||
		m.ID != original.ID || m.Sequence != original.Sequence || m.CreatedAt != original.CreatedAt || m.Kind != KindText ||
		m.SenderName != original.SenderName || m.SenderKind != original.SenderKind || m.IsCurrentDevice != (original.SenderDeviceID == device.Device.ID) {
		t.Fatalf("wrong edit result: %#v for original %#v", m, original)
	}
	return m
}

type editPage struct {
	Messages   []Message `json:"messages"`
	Edits      []Message `json:"edited_messages"`
	IDs        []string  `json:"retracted_ids"`
	Next       int64     `json:"next_cursor"`
	NextEdit   int64     `json:"next_edit_cursor"`
	NextRecall int64     `json:"next_retraction_cursor"`
}

func TestEditCatchUpAcrossDevicesAndPages(t *testing.T) {
	h, store := newRawTestApp(t, false)
	sender, peer := joinTestDevice(t, h, "Author Mac"), joinTestDevice(t, h, "Peer Android")
	ctx := t.Context()
	var originals []Message
	for range 6 {
		m, err := store.CreateTextForDevice(ctx, sender.Device, "original")
		if err != nil {
			t.Fatal(err)
		}
		originals = append(originals, m)
	}
	// A recipient has already seen all six original messages. Edit them out
	// of creation order, including a second edit to an old version after
	// intervening edits to other messages. Only the latest text may be sent.
	old := putEdit(t, h, peer, originals[0], "superseded", 0)
	var want []Message
	for _, i := range []int{3, 2, 4, 1} {
		want = append(want, putEdit(t, h, peer, originals[i], fmt.Sprintf("fixed %d", i), 0))
	}
	want = append(want, putEdit(t, h, sender, originals[0], "final correction", old.EditSequence))
	gone := putEdit(t, h, peer, originals[5], "recalled correction", 0)
	assertStatus(t, authenticatedRequest(t, h, http.MethodDelete, "/api/v1/messages/"+gone.ID, "", peer.Token), 200)
	newMessage, err := store.CreateTextForDevice(ctx, peer.Device, "new, not an edit")
	if err != nil {
		t.Fatal(err)
	}

	for _, reader := range []claimResponse{sender, peer} {
		after, afterEdit, afterRecall := originals[5].Sequence, int64(0), int64(0)
		for pageNum := 0; pageNum < 4; pageNum++ {
			path := fmt.Sprintf("/api/v1/messages?after=%d&after_edit=%d&after_retraction=%d&limit=2", after, afterEdit, afterRecall)
			r := authenticatedRequest(t, h, http.MethodGet, path, "", reader.Token)
			assertStatus(t, r, 200)
			var page editPage
			decodeResponse(t, r, &page)
			if pageNum == 0 {
				if len(page.Messages) != 1 || page.Messages[0].ID != newMessage.ID || !reflect.DeepEqual(page.IDs, []string{gone.ID}) || page.NextRecall <= 0 {
					t.Fatalf("independent streams: %#v", page)
				}
			} else if len(page.Messages) != 0 || len(page.IDs) != 0 || page.NextRecall != afterRecall {
				t.Fatalf("creation or recall replayed: %#v", page)
			}
			if page.Next != newMessage.Sequence || page.Edits == nil || len(page.Edits) != max(0, min(2, len(want)-2*pageNum)) {
				t.Fatalf("wrong page %d: %#v", pageNum, page)
			}
			for i, m := range page.Edits {
				expected := want[2*pageNum+i]
				expected.IsCurrentDevice = reader.Device.ID == sender.Device.ID
				if !reflect.DeepEqual(m, expected) || m.EditSequence <= afterEdit {
					t.Fatalf("wrong version: %#v, want %#v", m, expected)
				}
				afterEdit = m.EditSequence
			}
			if page.NextEdit != afterEdit {
				t.Fatalf("edit cursor = %d, want %d", page.NextEdit, afterEdit)
			}
			after, afterRecall = page.Next, page.NextRecall
		}
	}
	legacy := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", peer.Token)
	assertStatus(t, legacy, 200)
	assertJSONKeys(t, legacy.Body.Bytes(), "non-opt-in page", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor"})
	var page editPage
	decodeResponse(t, legacy, &page)
	if len(page.Messages) != 6 || !reflect.DeepEqual(page.Messages[0].Text, want[4].Text) || page.Messages[0].EditSequence != 0 {
		t.Fatalf("ordinary page does not reflect latest text: %#v", page)
	}
}

func TestEditValidationAndTargetErrors(t *testing.T) {
	h, store := newRawTestApp(t, false)
	dev := joinTestDevice(t, h, "Mac")
	m, err := store.CreateText(t.Context(), "Legacy", "original")
	if err != nil {
		t.Fatal(err)
	}
	path := "/api/v1/messages/" + m.ID + "/text"
	const valid = `{"text":"edit","expected_edit_sequence":0}`
	for _, body := range []string{`{}`, `{"text":"edit"}`, `{"expected_edit_sequence":0}`, `{"text":null,"expected_edit_sequence":0}`,
		`{"text":" \t","expected_edit_sequence":0}`, `{"text":"\ud800","expected_edit_sequence":0}`, `{"text":"` + string([]byte{0xff}) + `","expected_edit_sequence":0}`,
		`{"text":"edit","expected_edit_sequence":0,"edited_by":"spoof"}`, `{"text":"edit","expected_edit_sequence":0,"expected_edit_sequenc\u0065":0}`,
		valid + `{}`, `[]`, `{"text":"edit","expected_edit_sequence":`,
	} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path, body, dev.Token), 400)
	}
	for _, version := range []string{"null", "-1", "1.0", "0e0", `"0"`, "true", "[]", "9223372036854775808"} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path, `{"text":"edit","expected_edit_sequence":`+version+`}`, dev.Token), 400)
	}
	for _, body := range []string{strings.Repeat(" ", maxJSONBody) + valid, valid + strings.Repeat(" ", maxJSONBody),
		`{"text":"` + strings.Repeat("é", MaxTextBytes/2) + `a","expected_edit_sequence":0}`} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path, body, dev.Token), 413)
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path, valid, ""), 401)
	request := httptest.NewRequest(http.MethodPut, "http://127.0.0.1"+path, strings.NewReader(valid))
	request.Header.Set("Authorization", "Bearer "+dev.Token)
	request.Header.Set("Content-Type", "text/plain")
	response := httptest.NewRecorder()
	h.ServeHTTP(response, request)
	assertStatus(t, response, 415)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Origin", "https://other.example")
	response = httptest.NewRecorder()
	h.ServeHTTP(response, request)
	assertStatus(t, response, 403)

	file, err := store.CreateFile(t.Context(), "Sender", "test.txt", "text/plain", strings.NewReader("bytes"))
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+file.ID+"/text", valid, dev.Token), 400)
	for _, missing := range []string{"invalid", strings.Repeat("f", 32)} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+missing+"/text", valid, dev.Token), 404)
	}
	exact := putEdit(t, h, dev, m, strings.Repeat("é", MaxTextBytes/2), 0)
	r := authenticatedRequest(t, h, http.MethodPut, path, valid, dev.Token)
	assertStatus(t, r, 409)
	if code := errorCode(t, r); code != "edit_conflict" {
		t.Fatalf("conflict code: %s", code)
	}
	edits, next, err := store.ListEdits(t.Context(), 0, 5)
	if err != nil || len(edits) != 1 || next != exact.EditSequence || *edits[0].Text != *exact.Text {
		t.Fatalf("failed requests changed text: next=%d err=%v", next, err)
	}
}

func TestFailedEditRollsBackVersionClaim(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Editor")
	m, err := store.CreateText(t.Context(), "Legacy", "keep this")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`CREATE TRIGGER fail_edit BEFORE UPDATE OF text_body ON messages BEGIN SELECT RAISE(ABORT, 'cannot update'); END`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.EditText(t.Context(), device.Device.ID, m.ID, "not saved", 0); err == nil {
		t.Fatal("expected edit to fail")
	}
	messages, _, err := store.ListMessages(t.Context(), 0, 1)
	if err != nil || len(messages) != 1 || !reflect.DeepEqual(messages[0], m) {
		t.Fatalf("failed update changed message: %#v, %v", messages, err)
	}
	if _, err := store.db.Exec(`DROP TRIGGER fail_edit`); err != nil {
		t.Fatal(err)
	}
	putEdit(t, h, device, m, "safe to retry", 0)
}

func TestRevocationWhileReadingEditPreventsWrite(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, stale := joinTestDevice(t, h, "Owner"), joinTestDevice(t, h, "Revoked")
	m, err := store.CreateTextForDevice(t.Context(), owner.Device, "keep me")
	if err != nil {
		t.Fatal(err)
	}
	started, release := make(chan struct{}), make(chan struct{})
	body := &gatedReader{started: started, release: release, data: []byte(`{"text":"must not land","expected_edit_sequence":0}`)}
	r := httptest.NewRequest(http.MethodPut, "http://127.0.0.1/api/v1/messages/"+m.ID+"/text", body)
	r.Header.Set("Content-Type", "application/json")
	r.Header.Set("Authorization", "Bearer "+stale.Token)
	w := httptest.NewRecorder()
	done := make(chan struct{})
	go func() { h.ServeHTTP(w, r); close(done) }()
	<-started
	err = store.DeleteDevice(t.Context(), owner.Device.ID, stale.Device.ID)
	close(release)
	<-done
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, w, 401)
	messages, _, err := store.ListMessages(t.Context(), 0, 1)
	if err != nil || len(messages) != 1 || messages[0].EditSequence != 0 || *messages[0].Text != "keep me" {
		t.Fatalf("revoked edit persisted: %#v %v", messages, err)
	}
}

func TestEditCASAndDurabilityAfterRecall(t *testing.T) {
	dir := t.TempDir()
	ctx := t.Context()
	open := func() *Store {
		t.Helper()
		s, err := OpenStore(ctx, dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.Close() })
		return s
	}
	s, other := open(), open() // independent SQLite connections, not just a process mutex
	h := NewHandler(s, HandlerOptions{})
	one, two := joinTestDevice(t, h, "One"), joinTestDevice(t, h, "Two")
	m, err := s.CreateTextForDevice(ctx, one.Device, "before")
	if err != nil {
		t.Fatal(err)
	}
	type result struct {
		m   Message
		err error
	}
	start := make(chan struct{})
	results := make(chan result, 2)
	for _, tc := range []struct {
		s *Store
		d Device
	}{{s, one.Device}, {other, two.Device}} {
		go func() {
			<-start
			updated, err := tc.s.EditText(ctx, tc.d.ID, m.ID, tc.d.Name, 0)
			results <- result{updated, err}
		}()
	}
	close(start)
	a, b := <-results, <-results
	if a.err != nil {
		a, b = b, a
	}
	if a.err != nil || !errors.Is(b.err, ErrEditConflict) || a.m.EditedBy != *a.m.Text {
		t.Fatalf("concurrent edits: %#v / %#v", a, b)
	}
	if err := other.Close(); err != nil {
		t.Fatal(err)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = open()
	current, cursor, err := s.ListEdits(ctx, 0, 10)
	if err != nil || len(current) != 1 || !reflect.DeepEqual(current[0], a.m) || cursor != a.m.EditSequence {
		t.Fatalf("restart lost edit: %#v %v", current, err)
	}
	// A durable but unfinished recall must also take precedence over CAS.
	if _, err := s.db.Exec(`INSERT INTO retractions(message_id) VALUES (?)`, m.ID); err != nil {
		t.Fatal(err)
	}
	body := fmt.Sprintf(`{"text":"no resurrection","expected_edit_sequence":%d}`, cursor)
	h = NewHandler(s, HandlerOptions{})
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+m.ID+"/text", body, two.Token), 404)
	if page, _, err := s.ListEdits(ctx, 0, 10); err != nil || len(page) != 0 {
		t.Fatalf("tombstoned edit visible: %v %v", page, err)
	}
	if err := s.RetractMessage(ctx, two.Device.ID, m.ID); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+m.ID+"/text", body, two.Token), 404)
	var n int
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM message_edits`).Scan(&n); err != nil || n != 0 {
		t.Fatalf("recall left edit metadata: %d %v", n, err)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = open()
	if page, next, err := s.ListEdits(ctx, cursor, 1); err != nil || len(page) != 0 || next != cursor {
		t.Fatalf("empty page rewound: %v %d %v", page, next, err)
	}
	fresh, err := s.CreateText(ctx, "Legacy", "later")
	if err != nil {
		t.Fatal(err)
	}
	last, err := s.EditText(ctx, two.Device.ID, fresh.ID, "discoverable", 0)
	if err != nil || last.EditSequence <= cursor {
		t.Fatalf("reused sequence %d after %d: %v", last.EditSequence, cursor, err)
	}
	// First edit of a new message must arrive even for a client that was up to date before recall.
	page, next, err := s.ListEdits(ctx, cursor, 1)
	if err != nil || len(page) != 1 || next != last.EditSequence || page[0].ID != fresh.ID {
		t.Fatalf("missed later edit: %v %v", page, err)
	}
}

func TestEditorDisplayNameIsResolvedWhenRead(t *testing.T) {
	h, store := newRawTestApp(t, false)
	author, editor := joinTestDevice(t, h, "Author Mac"), joinTestDevice(t, h, "Editor Phone")
	original, err := store.CreateTextForDevice(t.Context(), author.Device, "original")
	if err != nil {
		t.Fatal(err)
	}
	if edited := putEdit(t, h, editor, original, "fixed", 0); edited.EditedByDisplayName != "" {
		t.Fatalf("an editor without a shared name has none: %#v", edited)
	}
	// Named after the edit: like the sender's, the editor's name is resolved when read.
	if err := store.setDeviceName(t.Context(), editor.Device.ID, "Max"); err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?after=0&after_edit=0&after_retraction=0", "", author.Token)
	assertStatus(t, r, 200)
	var page editPage
	decodeResponse(t, r, &page)
	if len(page.Edits) != 1 || page.Edits[0].EditedBy != "Editor Phone" || page.Edits[0].EditedByDisplayName != "Max" {
		t.Fatalf("editor names: %#v", page.Edits)
	}
}
