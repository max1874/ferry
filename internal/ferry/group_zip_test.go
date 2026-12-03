package ferry

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestBatchIdentityAndExactGroupZIP(t *testing.T) {
	h, s := newRawTestApp(t, false)
	a, b := joinTestDevice(t, h, "A"), joinTestDevice(t, h, "B")
	const key = "1234567890abcdef1234567890abcdef"
	upload := func(d claimResponse, name, body string) Message {
		t.Helper()
		m, e := s.createBatchFileForDevice(t.Context(), d.Device, name, "application/octet-stream", key, DefaultMaxFileBytes, strings.NewReader(body))
		if e != nil {
			t.Fatal(e)
		}
		return m
	}
	first := upload(a, "one.txt", "first")
	hidden := upload(a, "hidden.txt", "hidden")
	last := upload(a, "相片.jpg", "\x00\xfflast")
	other := upload(b, "other.txt", "other")
	if first.BatchID != last.BatchID || first.BatchID == other.BatchID || first.BatchID == key {
		t.Fatal("batch namespace was not device-qualified")
	}
	body := func(batch string, ids ...string) string {
		v, _ := json.Marshal(map[string]any{"batch_id": batch, "message_ids": ids})
		return string(v)
	}
	post := func(v string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, h, http.MethodPost, "/api/v1/export/group-zip-link", v, b.Token)
	}
	r := post(body(first.BatchID, last.ID, first.ID))
	assertStatus(t, r, 201)
	var link struct {
		URL string `json:"url"`
	}
	decodeResponse(t, r, &link)
	r = authenticatedRequest(t, h, http.MethodGet, link.URL, "", "")
	assertStatus(t, r, 200)
	z, e := zip.NewReader(bytes.NewReader(r.Body.Bytes()), int64(r.Body.Len()))
	if e != nil {
		t.Fatal(e)
	}
	if len(z.File) != 2 {
		t.Fatalf("got %d entries", len(z.File))
	}
	for i, want := range []string{"first", "\x00\xfflast"} {
		f, e := z.File[i].Open()
		if e != nil {
			t.Fatal(e)
		}
		got, e := io.ReadAll(f)
		f.Close()
		if e != nil || string(got) != want || z.File[i].Method != zip.Store {
			t.Fatal("original changed", e)
		}
	}
	if bytes.Contains(r.Body.Bytes(), []byte(hidden.ID)) || bytes.Contains(r.Body.Bytes(), []byte(other.ID)) || bytes.Contains(r.Body.Bytes(), []byte("conversation.txt")) {
		t.Fatal("included unselected data")
	}
	for _, v := range []string{body(first.BatchID, first.ID, other.ID), body(key, first.ID)} {
		assertStatus(t, post(v), 404)
	}
	for _, v := range []string{body(first.BatchID, first.ID, first.ID), body(first.BatchID), `{"batch_id":null,"message_ids":[]}`} {
		assertStatus(t, post(v), 400)
	}
	// A content change after issuance cannot produce a successful stale archive.
	r = post(body(first.BatchID, first.ID))
	assertStatus(t, r, 201)
	decodeResponse(t, r, &link)
	if err := s.RetractMessage(t.Context(), b.Device.ID, first.ID); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, link.URL, "", ""), 404)
}

func TestBatchHeaderRejectsAmbiguityAndPersists(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "A")
	post := func(headers []string, status int) Message {
		t.Helper()
		r := httptest.NewRequest("POST", "http://localhost/api/v1/messages/file", strings.NewReader(uploadHeader+"body\r\n--test--\r\n"))
		r.Header.Set("Authorization", "Bearer "+d.Token)
		r.Header.Set("Content-Type", "multipart/form-data; boundary=test")
		for _, v := range headers {
			r.Header.Add("X-Ferry-Batch-ID", v)
		}
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		assertStatus(t, w, status)
		var m Message
		if status == 201 {
			decodeResponse(t, w, &m)
		}
		return m
	}
	key := strings.Repeat("a", 32)
	a := post([]string{key}, 201)
	b := post([]string{key}, 201)
	if a.BatchID == "" || a.BatchID != b.BatchID || a.ID == b.ID {
		t.Fatal("batch must group sends without replacing item identity")
	}
	for _, v := range [][]string{{""}, {strings.Repeat("A", 32)}, {key, key}, {"short"}} {
		post(v, 400)
	}
	rows, _, err := s.ListMessages(t.Context(), 0, 10)
	if err != nil || len(rows) != 2 || rows[0].BatchID != a.BatchID {
		t.Fatal(rows, err)
	}
	// Selection crosses the reader page boundary without broadening membership.
	ids := []string{a.ID, b.ID}
	for i := 0; i < zipFilePage; i++ {
		m, err := s.createBatchFileForDevice(t.Context(), d.Device, fmt.Sprint(i)+".txt", "text/plain", key, DefaultMaxFileBytes, strings.NewReader("x"))
		if err != nil {
			t.Fatal(err)
		}
		ids = append(ids, m.ID)
	}
	data, _ := json.Marshal(map[string]any{"batch_id": a.BatchID, "message_ids": ids})
	r := authenticatedRequest(t, h, "POST", "/api/v1/export/group-zip-link", string(data), d.Token)
	assertStatus(t, r, 201)
	var link struct {
		URL string `json:"url"`
	}
	decodeResponse(t, r, &link)
	r = authenticatedRequest(t, h, "GET", link.URL, "", "")
	assertStatus(t, r, 200)
	z, err := zip.NewReader(bytes.NewReader(r.Body.Bytes()), int64(r.Body.Len()))
	if err != nil || len(z.File) != len(ids) {
		t.Fatalf("paged zip %v", err)
	}
}
