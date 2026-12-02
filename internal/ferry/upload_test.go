package ferry

import (
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"
)

const uploadHeader = "--test\r\nContent-Disposition: form-data; name=\"file\"; filename=\"test.bin\"\r\n\r\n"

func TestHTTPIncompleteOrExtraPartsNeverPublish(t *testing.T) {
	store := openTestStore(t)
	handler := testHandlerForStore(t, store)
	for _, tc := range []struct{ name, tail string }{
		{"missing closing boundary", ""},
		{"invalid closing boundary", "\r\n--test--oops\r\n"},
		{"truncated second part", "\r\n--test\r\n"},
		{"truncated second header", "\r\n--test\r\nContent-Type: text/plain"},
		{"malformed second header", "\r\n--test\r\nbroken\r\n\r\n"},
		{"extra field", "\r\n--test\r\nContent-Disposition: form-data; name=extra\r\n\r\nignored\r\n--test--\r\n"},
		{"duplicate file", "\r\n" + uploadHeader + "second\r\n--test--\r\n"},
		{"unnamed part", "\r\n--test\r\n\r\nignored\r\n--test--\r\n"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", strings.NewReader(uploadHeader+strings.Repeat("a", 16384)+tc.tail))
			request.Header.Set("Content-Type", "multipart/form-data; boundary=test")
			response := httptest.NewRecorder()
			handler.ServeHTTP(response, request)
			assertStatus(t, response, http.StatusBadRequest)
			if code := errorCode(t, response); code != "invalid_request" {
				t.Fatalf("error code = %q", code)
			}
			assertNoUpload(t, store)
		})
	}
}

func TestHTTPUploadEnvelopeLimit(t *testing.T) {
	store := openTestStore(t)
	handler := testHandlerForStore(t, store)
	// Even a tiny valid file cannot smuggle an unbounded epilogue. Check both
	// the Content-Length preflight and an unknown-length body.
	const limit = 1024
	assertStatus(t, requestJSON(t, handler, http.MethodPut, fileLimitPath, fmt.Sprintf(`{"max_file_bytes":%d,"expected_max_file_bytes":%d}`, limit, DefaultMaxFileBytes)), http.StatusOK)
	const over = limit + multipartOverhead + 1
	for _, length := range []int64{over, -1} {
		prefix := uploadHeader + "x\r\n--test--\r\n"
		body := io.MultiReader(strings.NewReader(prefix), io.LimitReader(zeroReader{}, over-int64(len(prefix))))
		request := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", body)
		request.ContentLength = length
		request.Header.Set("Content-Type", "multipart/form-data; boundary=test")
		response := httptest.NewRecorder()
		handler.ServeHTTP(response, request)
		assertStatus(t, response, http.StatusRequestEntityTooLarge)
		assertNoUpload(t, store)
	}
}

type transferRecorder struct {
	*httptest.ResponseRecorder
	read, write time.Time
}

type uploadCountingReader struct {
	io.Reader
	n int
}

func (r *uploadCountingReader) Read(p []byte) (int, error) {
	n, err := r.Reader.Read(p)
	r.n += n
	return n, err
}

func TestHTTPUploadStopsReadingAfterFileLimit(t *testing.T) {
	store := openTestStore(t)
	handler := testHandlerForStore(t, store)
	assertStatus(t, requestJSON(t, handler, http.MethodPut, fileLimitPath, `{"max_file_bytes":1024,"expected_max_file_bytes":536870912}`), http.StatusOK)
	body := &uploadCountingReader{Reader: io.MultiReader(strings.NewReader(uploadHeader), io.LimitReader(zeroReader{}, 1<<30), strings.NewReader("\r\n--test--\r\n"))}
	r := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", body)
	r.ContentLength = -1
	r.Header.Set("Content-Type", "multipart/form-data; boundary=test")
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, r)
	assertStatus(t, w, http.StatusRequestEntityTooLarge)
	if body.n > 1024+32<<10 {
		t.Fatalf("oversized upload read %d bytes", body.n)
	}
	if !strings.Contains(w.Body.String(), "1024 bytes") {
		t.Fatalf("limit missing from error: %s", w.Body)
	}
	assertNoUpload(t, store)
}

func (w *transferRecorder) SetReadDeadline(t time.Time) error  { w.read = t; return nil }
func (w *transferRecorder) SetWriteDeadline(t time.Time) error { w.write = t; return nil }

func TestHTTPFileTransferDeadlines(t *testing.T) {
	handler := newTestHandler(t)
	start := time.Now()
	// A final CRLF is optional. Empty files must still reach publication.
	request := httptest.NewRequest(http.MethodPost, "http://127.0.0.1/api/v1/messages/file", strings.NewReader(uploadHeader+"\r\n--test--"))
	request.Header.Set("Content-Type", "multipart/form-data; boundary=test")
	upload := &transferRecorder{ResponseRecorder: httptest.NewRecorder()}
	handler.ServeHTTP(upload, request)
	assertStatus(t, upload.ResponseRecorder, http.StatusCreated)
	if upload.read.Before(start.Add(40*time.Minute)) || !upload.write.After(upload.read) {
		t.Fatalf("upload read/write deadlines = %v / %v", upload.read, upload.write)
	}
	var message Message
	decodeResponse(t, upload.ResponseRecorder, &message)
	if message.File == nil || message.File.Size != 0 {
		t.Fatalf("empty file = %#v", message.File)
	}
	download := &transferRecorder{ResponseRecorder: httptest.NewRecorder()}
	handler.ServeHTTP(download, httptest.NewRequest(http.MethodGet, "http://127.0.0.1"+message.File.DownloadURL, nil))
	assertStatus(t, download.ResponseRecorder, http.StatusOK)
	if !download.read.IsZero() || download.write.Before(start.Add(40*time.Minute)) {
		t.Fatalf("download read/write deadlines = %v / %v", download.read, download.write)
	}
}

func assertNoUpload(t *testing.T, store *Store) {
	t.Helper()
	rows, _, err := store.ListMessages(t.Context(), 0, 10)
	if err != nil || len(rows) != 0 {
		t.Fatalf("messages after rejected upload = %v, %v", rows, err)
	}
	entries, err := os.ReadDir(store.blobsDir)
	if err != nil || len(entries) != 0 {
		t.Fatalf("blobs after rejected upload = %v, %v", entries, err)
	}
}
