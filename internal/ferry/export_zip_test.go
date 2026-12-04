package ferry

import (
	"archive/zip"
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

type zipMutationWriter struct {
	http.ResponseWriter
	after func()
}

func (w *zipMutationWriter) Write(p []byte) (int, error) {
	n, e := w.ResponseWriter.Write(p)
	if w.after != nil {
		f := w.after
		w.after = nil
		f()
	}
	return n, e
}
func (w *zipMutationWriter) FlushError() error { return nil }

func TestFullZIPTranscriptOriginalsAndRevisionSeal(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Exporter")
	text, err := s.CreateTextForDevice(t.Context(), d.Device, "notes in English 中文")
	if err != nil {
		t.Fatal(err)
	}
	file, err := s.CreateFileForDevice(t.Context(), d.Device, "a.bin", "application/octet-stream", strings.NewReader("\x00\xfforiginal"))
	if err != nil {
		t.Fatal(err)
	}
	issue := func() string {
		r := authenticatedRequest(t, h, "POST", "/api/v1/export/zip-link", "", d.Token)
		assertStatus(t, r, 201)
		var l struct {
			URL string `json:"url"`
		}
		decodeResponse(t, r, &l)
		return l.URL
	}
	u := issue()
	r := authenticatedRequest(t, h, "GET", u, "", "")
	assertStatus(t, r, 200)
	z, err := zip.NewReader(bytes.NewReader(r.Body.Bytes()), int64(r.Body.Len()))
	if err != nil {
		t.Fatal(err)
	}
	if len(z.File) != 2 || z.File[0].Name != "conversation.txt" || !strings.Contains(z.File[1].Name, file.ID) {
		t.Fatal("wrong ZIP content")
	}
	for i, f := range z.File {
		reader, e := f.Open()
		if e != nil {
			t.Fatal(e)
		}
		body, e := io.ReadAll(reader)
		reader.Close()
		if e != nil {
			t.Fatal(e)
		}
		if i == 0 && (!strings.Contains(string(body), *text.Text) || !strings.Contains(string(body), z.File[1].Name)) {
			t.Fatal("incomplete transcript")
		}
		if i == 1 && string(body) != "\x00\xfforiginal" {
			t.Fatal("original changed")
		}
	}
	assertStatus(t, authenticatedRequest(t, h, "POST", "/api/v1/export/zip-link", "{}", d.Token), 400)
	// Mutation after the first streamed bytes must prevent a valid central-directory seal.
	u = issue()
	w := httptest.NewRecorder()
	hook := &zipMutationWriter{ResponseWriter: w, after: func() {
		if _, e := s.EditText(t.Context(), d.Device.ID, text.ID, "changed", 0); e != nil {
			t.Fatal(e)
		}
	}}
	func() {
		defer func() {
			if p := recover(); p != http.ErrAbortHandler {
				t.Fatalf("expected transport abort, got %v", p)
			}
		}()
		h.ServeHTTP(hook, httptest.NewRequest("GET", "http://localhost"+u, nil))
	}()
	if _, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len())); err == nil {
		t.Fatal("changed export produced a complete ZIP")
	}
}

func TestSingleDownloadStatusDoesNotClaimLocalSave(t *testing.T) {
	h, s := newRawTestApp(t, false)
	a, b := joinTestDevice(t, h, "A"), joinTestDevice(t, h, "B")
	file, e := s.CreateFileForDevice(t.Context(), a.Device, "test.txt", "text/plain", strings.NewReader("hello"))
	if e != nil {
		t.Fatal(e)
	}
	r := authenticatedRequest(t, h, "POST", "/api/v1/files/"+file.ID+"/link", "", b.Token)
	assertStatus(t, r, 201)
	var l struct {
		URL string `json:"url"`
	}
	decodeResponse(t, r, &l)
	status := func(want string) {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", l.URL+"/status", "", b.Token)
		assertStatus(t, r, 200)
		var p struct{ State string }
		decodeResponse(t, r, &p)
		if p.State != want {
			t.Fatalf("state %s want %s", p.State, want)
		}
	}
	status("pending")
	assertStatus(t, authenticatedRequest(t, h, "HEAD", l.URL, "", ""), 200)
	status("pending")
	assertStatus(t, authenticatedRequest(t, h, "GET", l.URL+"/status", "", a.Token), 404)
	assertStatus(t, authenticatedRequest(t, h, "GET", l.URL, "", ""), 200)
	status("sent")
	if e = s.DeleteDevice(t.Context(), a.Device.ID, b.Device.ID); e != nil {
		t.Fatal(e)
	}
	assertStatus(t, authenticatedRequest(t, h, "GET", l.URL, "", ""), 404)
}

// Another device's activity after issuance must not fail the download; the
// archive keeps what existed when it was issued.
func TestFullZIPIgnoresLaterMessages(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Exporter")
	other := joinTestDevice(t, h, "Phone")
	if _, err := s.CreateFileForDevice(t.Context(), d.Device, "kept.bin", "application/octet-stream", strings.NewReader("kept")); err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, "POST", "/api/v1/export/zip-link", "", d.Token)
	assertStatus(t, r, 201)
	var l struct {
		URL string `json:"url"`
	}
	decodeResponse(t, r, &l)
	later, err := s.CreateTextForDevice(t.Context(), other.Device, "sent after the link")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.CreateFileForDevice(t.Context(), other.Device, "later.bin", "application/octet-stream", strings.NewReader("later")); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, "PUT", "/api/v1/messages/"+later.ID+"/favorite", `{"favorite":true}`, other.Token), 200)
	r = authenticatedRequest(t, h, "GET", l.URL, "", "")
	assertStatus(t, r, 200)
	z, err := zip.NewReader(bytes.NewReader(r.Body.Bytes()), int64(r.Body.Len()))
	if err != nil {
		t.Fatal(err)
	}
	if len(z.File) != 2 || !strings.HasSuffix(z.File[1].Name, "-kept.bin") || bytes.Contains(r.Body.Bytes(), []byte("sent after the link")) {
		t.Fatal("archive does not match the issued snapshot")
	}
}
