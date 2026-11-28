package ferry

import (
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBatchIdentityIsPerExplicitSendAndDevice(t *testing.T) {
	ctx := t.Context()
	dir := t.TempDir()
	store, err := OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = store.Close() }()
	h := NewHandler(store, HandlerOptions{})
	a, b := joinEditDevice(t, h, "A"), joinEditDevice(t, h, "B")
	const first = "00000001000000020000000300000004"
	const second = "00000001000000020000000300000005"
	post := func(token string, status int, ids ...string) Message {
		t.Helper()
		req := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/messages/file", strings.NewReader(uploadHeader+"body\r\n--test--\r\n"))
		req.Header.Set("Content-Type", "multipart/form-data; boundary=test")
		req.Header.Set("Authorization", "Bearer "+token)
		for _, id := range ids {
			req.Header.Add("X-Ferry-Batch-ID", id)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		assertStatus(t, w, status)
		var m Message
		if status == 201 {
			decodeResponse(t, w, &m)
		}
		return m
	}
	one := post(a.Token, 201, first)
	other := post(b.Token, 201, first)
	next := post(a.Token, 201, second)
	legacy := post(a.Token, 201)
	retry := post(a.Token, 201, first)
	if !validID(one.BatchID) || one.BatchID != retry.BatchID || one.BatchID == other.BatchID || one.BatchID == next.BatchID || one.ID == retry.ID || legacy.BatchID != "" || first == one.BatchID {
		t.Fatal("batch identity lost its device/send boundary or substituted for item identity")
	}
	for _, id := range []string{"", strings.ToUpper("abcdefabcdefabcdefabcdefabcdef12"), strings.Repeat("1", 31), strings.Repeat("1", 33)} {
		post(a.Token, 400, id)
	}
	post(a.Token, 400, first, second)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	store, err = OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	rows, _, err := store.ListMessages(ctx, 0, 20)
	if err != nil || len(rows) != 5 {
		t.Fatal(len(rows), err)
	}
	for i, m := range []Message{one, other, next, legacy, retry} {
		if rows[i].BatchID != m.BatchID || rows[i].ID != m.ID {
			t.Fatal("lost original ID or batch after restart")
		}
	}
	if err := store.RetractMessage(ctx, b.Device.ID, one.ID); err != nil {
		t.Fatal(err)
	}
	found, err := store.search(ctx, searchQuery{kinds: []string{"file"}, limit: 10})
	if err != nil || len(found.Messages) != 4 || found.Messages[0].ID != retry.ID || found.Messages[0].BatchID != one.BatchID {
		t.Fatal("removing one file disturbed the surviving member", err)
	}
}
