package ferry

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"mime"
	"net/http"
	"net/http/httptest"
	"os"
	"path"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const zipLinkPath = "/api/v1/export/zip-link"

func zipURL(t *testing.T, h http.Handler, token string) (string, time.Time) {
	t.Helper()
	return postZIPLink(t, h, token, zipLinkPath, "")
}

func postZIPLink(t *testing.T, h http.Handler, token, endpoint, body string) (string, time.Time) {
	t.Helper()
	r := authenticatedRequest(t, h, http.MethodPost, endpoint, body, token)
	assertStatus(t, r, 201)
	assertJSONKeys(t, r.Body.Bytes(), "ZIP link", []string{"expires_at", "url"})
	var link struct {
		URL     string    `json:"url"`
		Expires time.Time `json:"expires_at"`
	}
	decodeResponse(t, r, &link)
	ticket, ok := strings.CutPrefix(link.URL, "/api/v1/export/downloads/")
	if _, canonical := hashDeviceToken(ticket); !ok || !canonical || ticket == token || link.Expires.IsZero() || r.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("invalid ZIP link response")
	}
	return link.URL, link.Expires
}

func assertZIPHeaders(t *testing.T, h http.Header, archiveID string) {
	t.Helper()
	disp, args, err := mime.ParseMediaType(h.Get("Content-Disposition"))
	if err != nil || disp != "attachment" || args["filename"] != "Ferry-"+archiveID+".zip" || h.Get("Content-Type") != "application/zip" || h.Get("Cache-Control") != "private, no-store" || h.Get("X-Accel-Buffering") != "no" || h.Get("Content-Encoding") != "" || h.Get("Accept-Ranges") != "none" {
		t.Fatalf("wrong ZIP headers: %v", h)
	}
}

func TestZIPMatchesDirectoryExport(t *testing.T) {
	h, store := newRawTestApp(t, false)
	ctx := t.Context()
	a, b := joinEditDevice(t, h, "Author"), joinEditDevice(t, h, "编辑")
	verify := func(contents map[string]string) {
		t.Helper()
		p := getExport(t, h, a.Token, "limit=200")
		url, _ := zipURL(t, h, a.Token)
		w := authenticatedRequest(t, h, http.MethodGet, url, "", "")
		assertStatus(t, w, 200)
		assertZIPHeaders(t, w.Header(), p.ArchiveID)
		var transcript strings.Builder
		names := []string{"conversation.txt"}
		for _, item := range p.Items {
			transcript.WriteString(item.Entry)
			if item.File != nil {
				if !strings.HasPrefix(item.File.Path, "files/"+item.ID+"-") || path.Dir(item.File.Path) != "files" {
					t.Fatal("unsafe attachment path")
				}
				names = append(names, item.File.Path)
				contents[item.File.Path] = contents[item.ID]
			}
		}
		contents["conversation.txt"] = transcript.String()
		z, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len()))
		if err != nil || len(z.File) != len(names) {
			t.Fatalf("ZIP incomplete or contained extra data: %v", err)
		}
		for i, f := range z.File {
			want := contents[names[i]]
			if f.Name != names[i] || f.Method != zip.Store || f.CRC32 != crc32.ChecksumIEEE([]byte(want)) || f.UncompressedSize64 != uint64(len(want)) || f.CompressedSize64 != f.UncompressedSize64 {
				t.Fatalf("wrong name, size, method or CRC: %s", f.Name)
			}
			r, err := f.Open()
			if err != nil {
				t.Fatal(err)
			}
			got, err := io.ReadAll(r)
			r.Close()
			if err != nil || string(got) != want {
				t.Fatalf("wrong member bytes: %s", f.Name)
			}
		}
		for _, secret := range []string{a.Token, b.Token, path.Base(url), a.Device.ID, "must-not-export", "old draft", "recalled content", "SQLite format 3", ".ferry-receipts"} {
			if bytes.Contains(w.Body.Bytes(), []byte(secret)) {
				t.Fatal("unrelated or secret data in archive")
			}
		}
	}
	verify(map[string]string{}) // empty timeline still has the empty transcript
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/settings/access", `{"password":"must-not-export"}`, b.Token), 200)
	m, err := store.CreateTextForDevice(ctx, a.Device, "old draft")
	if err != nil {
		t.Fatal(err)
	}
	putEdit(t, h, b, m, " 改\r\n\n\tlast line ", 0)
	if _, err := store.setFavorite(ctx, a.Device.ID, m.ID, true); err != nil {
		t.Fatal(err)
	}
	contents := make(map[string]string)
	for i := range zipFilePage + 1 {
		var body string
		if i != 0 {
			body = fmt.Sprintf("b\x00\xff%04d", i)
		}
		f, err := store.CreateFileForDevice(ctx, b.Device, `../../..\evil:相片?.png`, "image/png", strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		contents[f.ID] = body
	}
	gone, err := store.CreateFileForDevice(ctx, b.Device, "gone", "text/plain", strings.NewReader("recalled content"))
	if err != nil {
		t.Fatal(err)
	}
	if err := store.RetractMessage(ctx, a.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	verify(contents)
}

func TestActiveScopedZIPSurvivesSiblingEdit(t *testing.T) {
	d := newDownloadTest(t, "default file must stay out")
	a := newExportTestTimeline(t, d, d.phone.Token, "A")
	b := newExportTestTimeline(t, d, d.phone.Token, "B")
	ctxA, ctxB := withTimeline(t.Context(), a), withTimeline(t.Context(), b)
	other, err := d.store.CreateText(ctxB, "Sender", "B only")
	if err != nil {
		t.Fatal(err)
	}
	const body = "only A should be here"
	file, err := d.store.CreateFile(ctxA, "Sender", "a.bin", "application/octet-stream", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	if n, err := d.store.zipFileCount(ctxA, 1); err != nil || n != 1 {
		t.Fatalf("count crossed timelines: %d, %v", n, err)
	}
	base := "/api/v1/timelines/" + a + "/export"
	page := getExportAt(t, d, d.phone.Token, base, "")
	url, _ := postZIPLink(t, d, d.phone.Token, base+"/zip-link", "")
	head := authenticatedRequest(t, d, "HEAD", url, "", "")
	assertStatus(t, head, 200)
	assertZIPHeaders(t, head.Header(), page.ArchiveID)
	w := httptest.NewRecorder()
	hook := &zipTestWriter{ResponseWriter: w}
	hook.afterWrite = func(_ []byte) {
		hook.afterWrite = nil
		if _, err := d.store.EditText(ctxB, d.owner.Device.ID, other.ID, "B edited mid-transfer", 0); err != nil {
			t.Fatal(err)
		}
	}
	// A browser navigates to the canonical ticket URL without a Bearer. Even
	// an ambient request scope for B must not influence what the grant reads.
	d.ServeHTTP(hook, httptest.NewRequestWithContext(ctxB, "GET", "http://localhost"+url, nil))
	assertStatus(t, w, 200)
	assertZIPHeaders(t, w.Header(), page.ArchiveID)
	z, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len()))
	if hook.afterWrite != nil || err != nil || len(z.File) != 2 {
		t.Fatalf("sibling edit broke or contaminated active ZIP: %v", err)
	}
	item := transcriptItem(file, false)
	for name, want := range map[string]string{"conversation.txt": item.Entry, item.File.Path: body} {
		f, err := z.Open(name)
		if err != nil {
			t.Fatal(err)
		}
		data, err := io.ReadAll(f)
		f.Close()
		if err != nil || string(data) != want {
			t.Fatalf("%s: incorrect exported bytes, err=%v", name, err)
		}
	}
	// Removing the issuer's timeline between flush and seal must abort even
	// if the bytes and central directory have already been written.
	partial := httptest.NewRecorder()
	hook = &zipTestWriter{ResponseWriter: partial, onFlush: func() error {
		r := authenticatedRequest(t, d, "DELETE", "/api/v1/timelines/"+a, fmt.Sprintf(`{"confirmation":"Deletar tudo","revision":%q}`, page.Revision), d.owner.Token)
		assertStatus(t, r, 200)
		return nil
	}}
	serveAborted(t, d, hook, httptest.NewRequest("GET", "http://localhost"+url, nil))
	if _, err := zip.NewReader(bytes.NewReader(partial.Body.Bytes()), int64(partial.Body.Len())); err == nil {
		t.Fatal("sealed an archive after its timeline was deleted")
	}
	assertStatus(t, authenticatedRequest(t, d, "HEAD", url, "", ""), 404)
}

func TestZIPAdmission(t *testing.T) {
	d := newDownloadTest(t, "")
	issue := func() string {
		u, exp := zipURL(t, d, d.phone.Token)
		if !exp.Equal(d.now.Add(zipLinkLifetime)) {
			t.Fatal("incorrect expiration")
		}
		return u
	}
	for _, token := range []string{"", "invalid"} {
		w := authenticatedRequest(t, d, http.MethodPost, zipLinkPath, "", token)
		assertStatus(t, w, 401)
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("cacheable rejection")
		}
	}
	for _, body := range []string{"{}", "\n"} {
		assertStatus(t, authenticatedRequest(t, d, http.MethodPost, zipLinkPath, body, d.phone.Token), 400)
	}
	chunked := httptest.NewRequest(http.MethodPost, "http://localhost"+zipLinkPath, strings.NewReader("x"))
	chunked.ContentLength = -1
	chunked.TransferEncoding = []string{"chunked"}
	chunked.Header.Set("Authorization", "Bearer "+d.phone.Token)
	rejection := httptest.NewRecorder()
	d.ServeHTTP(rejection, chunked)
	assertStatus(t, rejection, 400)
	u := issue()
	file := d.link(t)
	invalid := authenticatedRequest(t, d, http.MethodGet, "/api/v1/export/downloads/invalid", "", "")
	assertStatus(t, invalid, 404)
	denied := func(h http.Handler, url string) {
		t.Helper()
		w := authenticatedRequest(t, h, http.MethodGet, url, "", "")
		assertStatus(t, w, 404)
		if w.Body.String() != invalid.Body.String() || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Content-Disposition") != "" {
			t.Fatal("distinguishable ticket failure")
		}
	}
	denied(d, strings.Replace(file, "/downloads/", "/export/downloads/", 1))
	denied(d, strings.Replace(u, "/export/downloads/", "/downloads/", 1))
	denied(d, "/api/v1/export/downloads/"+d.phone.Token)
	denied(newHandler(d.store, HandlerOptions{}, func() time.Time { return d.now }), u)
	d.now = d.now.Add(zipLinkLifetime)
	denied(d, u)
	u = issue()
	if _, err := d.store.setFavorite(t.Context(), d.owner.Device.ID, d.file.ID, true); err != nil {
		t.Fatal(err)
	}
	denied(d, u)
	u = issue()
	if _, err := d.store.db.Exec(`UPDATE timelines SET archive_id=lower(hex(randomblob(16))) WHERE id='default'`); err != nil {
		t.Fatal(err)
	}
	denied(d, u) // same revision, but not the original archive
	u = issue()
	if err := d.store.DeleteDevice(t.Context(), d.owner.Device.ID, d.phone.Device.ID); err != nil {
		t.Fatal(err)
	}
	denied(d, u)
	assertStatus(t, authenticatedRequest(t, d, http.MethodPost, zipLinkPath, "", d.phone.Token), 401)
	if _, err := d.store.db.Exec(`UPDATE timelines SET archive_id='../not-canonical' WHERE id='default'`); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, d, http.MethodPost, zipLinkPath, "", d.owner.Token), 500)
}

type zipTestWriter struct {
	http.ResponseWriter
	afterWrite func([]byte)
	onFlush    func() error
}

func (w *zipTestWriter) Write(p []byte) (int, error) {
	n, err := w.ResponseWriter.Write(p)
	if w.afterWrite != nil {
		w.afterWrite(p[:n])
	}
	return n, err
}
func (w *zipTestWriter) FlushError() error {
	if w.onFlush != nil {
		return w.onFlush()
	}
	return nil
}

func TestZIPReaderAndTicketLimits(t *testing.T) {
	d := newDownloadTest(t, strings.Repeat("x", zipBufferSize*2))
	archive := getExport(t, d, d.phone.Token, "").ArchiveID
	urls := make([]string, maxZIPLinks)
	for i := range urls {
		urls[i], _ = zipURL(t, d, d.phone.Token)
	}
	assertStatus(t, authenticatedRequest(t, d, http.MethodPost, zipLinkPath, "", d.phone.Token), 429)
	get := func(i int, code int) {
		assertStatus(t, authenticatedRequest(t, d, http.MethodGet, urls[i], "", ""), code)
	}
	var run func(int)
	run = func(i int) {
		w := httptest.NewRecorder()
		hook := &zipTestWriter{ResponseWriter: w}
		hook.afterWrite = func(p []byte) {
			hook.afterWrite = nil
			get(i, 429) // same ticket cannot fan out
			if i+1 < maxZIPReaders {
				run(i + 1)
				return
			}
			get(i+1, 429)
			head := authenticatedRequest(t, d, http.MethodHead, urls[i], "", "")
			assertStatus(t, head, 200)
			assertZIPHeaders(t, head.Header(), archive)
			if head.Body.Len() != 0 {
				t.Fatal("HEAD streamed a body")
			}
			r := httptest.NewRequest(http.MethodGet, "http://localhost"+urls[i], nil)
			r.Header.Set("Range", "bytes=1-3")
			probe := httptest.NewRecorder()
			d.ServeHTTP(probe, r)
			assertStatus(t, probe, 416)
			d.now = d.now.Add(zipLinkLifetime)
			get(0, 404)
			urls[i+1], _ = zipURL(t, d, d.phone.Token) // expired entries pruned, active slots not reset
			get(i+1, 429)
		}
		d.ServeHTTP(hook, httptest.NewRequest(http.MethodGet, "http://localhost"+urls[i], nil))
		if _, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len())); err != nil {
			t.Fatalf("admitted GET failed across expiry: %v", err)
		}
	}
	run(0)
	get(maxZIPReaders, 200)
}

func TestZIPPrebodySourceFailuresAndLightHEAD(t *testing.T) {
	for _, mode := range []string{"missing", "short", "directory"} {
		t.Run(mode, func(t *testing.T) {
			d := newDownloadTest(t, "short file")
			u, _ := zipURL(t, d, d.phone.Token)
			file := filepath.Join(d.store.blobsDir, d.file.ID+".blob")
			if err := os.Remove(file); err != nil {
				t.Fatal(err)
			}
			code := 500
			switch mode {
			case "missing":
				code = 404
			case "short":
				if err := os.WriteFile(file, []byte("x"), 0600); err != nil {
					t.Fatal(err)
				}
			case "directory":
				if err := os.Mkdir(file, 0700); err != nil {
					t.Fatal(err)
				}
			}
			assertStatus(t, authenticatedRequest(t, d, http.MethodHead, u, "", ""), 200)
			w := authenticatedRequest(t, d, http.MethodGet, u, "", "")
			assertStatus(t, w, code)
			if w.Header().Get("Content-Disposition") != "" || w.Header().Get("Content-Type") != "application/json" {
				t.Fatal("prebody error disguised as attachment")
			}
		})
	}
}

func serveAborted(t *testing.T, h http.Handler, w http.ResponseWriter, r *http.Request) {
	t.Helper()
	defer func() {
		if v := recover(); v != http.ErrAbortHandler {
			t.Fatalf("want transport abort, got %v", v)
		}
	}()
	h.ServeHTTP(w, r)
}

func TestZIPStreamAbortsWithoutSeal(t *testing.T) {
	for _, mode := range []string{"edit", "recall", "revoke", "truncate", "missing", "cancel", "late favorite", "broken flush"} {
		t.Run(mode, func(t *testing.T) {
			d := newDownloadTest(t, strings.Repeat("media", zipBufferSize))
			text, err := d.store.CreateText(t.Context(), "author", "before")
			if err != nil {
				t.Fatal(err)
			}
			u, _ := zipURL(t, d, d.phone.Token)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			w := httptest.NewRecorder()
			hook := &zipTestWriter{ResponseWriter: w}
			var bytesAtCancel int
			source := filepath.Join(d.store.blobsDir, d.file.ID+".blob")
			hook.afterWrite = func(p []byte) {
				if !bytes.Contains(p, []byte("mediamedia")) {
					return
				}
				hook.afterWrite = nil
				switch mode {
				case "edit":
					_, err = d.store.EditText(ctx, d.owner.Device.ID, text.ID, "changed", 0)
				case "recall":
					err = d.store.RetractMessage(ctx, d.owner.Device.ID, d.file.ID)
				case "revoke":
					err = d.store.DeleteDevice(ctx, d.owner.Device.ID, d.phone.Device.ID)
				case "truncate":
					err = os.Truncate(source, 1)
				case "missing":
					err = os.Remove(source)
				case "cancel":
					bytesAtCancel = w.Body.Len()
					cancel()
				}
				if err != nil {
					t.Fatal(err)
				}
			}
			hook.onFlush = func() error {
				if mode == "late favorite" {
					if !bytes.Contains(w.Body.Bytes(), []byte("PK\x01\x02")) {
						t.Fatal("expected central directory before the seal gate")
					}
					_, err := d.store.setFavorite(ctx, d.owner.Device.ID, text.ID, true)
					return err
				}
				if mode == "broken flush" {
					return io.ErrClosedPipe
				}
				return nil
			}
			serveAborted(t, d, hook, httptest.NewRequestWithContext(ctx, http.MethodGet, "http://localhost"+u, nil))
			if !bytes.HasPrefix(w.Body.Bytes(), []byte("PK\x03\x04")) || bytes.Contains(w.Body.Bytes(), []byte(`{"error":`)) {
				t.Fatal("wrong partial response")
			}
			if _, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len())); err == nil {
				t.Fatal("sealed partial archive")
			}
			if mode == "cancel" {
				if w.Body.Len() != bytesAtCancel || bytesAtCancel >= int(d.file.File.Size) {
					t.Fatalf("continued writing a canceled file: %d bytes", w.Body.Len())
				}
				assertStatus(t, authenticatedRequest(t, d, http.MethodGet, u, "", ""), 200) // slot released
			}
		})
	}
}

type zipPipeResponse struct {
	http.ResponseWriter
	w *io.PipeWriter
}

func (w zipPipeResponse) Write(p []byte) (int, error) { return w.w.Write(p) }

// The synthetic client consumes and checks the ZIP as a stream too: no
// archive-sized recorder/tempfile, socket, external publisher or browser.
func TestZIPLargePagedTranscript(t *testing.T) {
	h, store := newRawTestApp(t, false)
	a := joinEditDevice(t, h, "Reader")
	const rows = 513
	const stamp = "2026-01-02T03:04:05Z"
	body := strings.Repeat("界", MaxTextBytes/3)
	_, err := store.db.Exec(`WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<?)
		INSERT INTO messages(id,kind,sender_name,text_body,created_at) SELECT printf('%032x',i),'text','Writer',?,? FROM n`, rows, body, stamp)
	if err != nil {
		t.Fatal(err)
	}
	record := []byte("[" + stamp + "] Writer\n" + body + "\n\n")
	size := int64(rows * len(record))
	want := crc32.NewIEEE()
	for range rows {
		want.Write(record)
	}
	if size <= 32<<20 {
		t.Fatal("fixture below browser limit")
	}
	u, _ := zipURL(t, h, a.Token)
	r, w := io.Pipe()
	defer r.Close()
	response := zipPipeResponse{httptest.NewRecorder(), w}
	start := time.Now()
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer func() {
			if p := recover(); p != nil {
				w.CloseWithError(fmt.Errorf("handler aborted: %v", p))
			} else {
				w.Close()
			}
		}()
		h.ServeHTTP(response, httptest.NewRequest(http.MethodGet, "http://localhost"+u, nil))
	}()
	var header [30]byte
	if _, err := io.ReadFull(r, header[:]); err != nil {
		t.Fatal(err)
	}
	first := time.Since(start)
	select {
	case <-done:
		t.Fatal("server already finished when client read ZIP prefix")
	default:
	}
	if string(header[:4]) != "PK\x03\x04" || binary.LittleEndian.Uint16(header[8:10]) != zip.Store {
		t.Fatal("not a stored ZIP member")
	}
	nameLen := binary.LittleEndian.Uint16(header[26:28])
	extraLen := binary.LittleEndian.Uint16(header[28:30])
	name := make([]byte, int(nameLen)+int(extraLen))
	if _, err := io.ReadFull(r, name); err != nil || string(name[:nameLen]) != "conversation.txt" {
		t.Fatal("incorrect local header")
	}
	got := crc32.NewIEEE()
	if _, err := io.CopyN(got, r, size); err != nil || got.Sum32() != want.Sum32() {
		t.Fatalf("truncated or incorrect paged transcript: %v", err)
	}
	tail, err := io.ReadAll(io.LimitReader(r, 1024))
	if err != nil || len(tail) < 22+16 || len(tail) == 1024 || binary.LittleEndian.Uint32(tail[4:8]) != want.Sum32() || string(tail[len(tail)-22:len(tail)-18]) != "PK\x05\x06" {
		t.Fatalf("bad descriptor/central directory: %v", err)
	}
	<-done
	t.Logf("synthetic io.Pipe client: %d rows, %d transcript bytes, %d ZIP bytes, method 0, first 30 ZIP bytes at %s (handler still active), complete in %s", rows, size, size+int64(len(header)+len(name)+len(tail)), first, time.Since(start))
}

func TestZIPRejectsCountOverflowRatherThanDroppingFiles(t *testing.T) {
	d := newDownloadTest(t, "")
	ctx := t.Context()
	if n, err := d.store.zipFileCount(ctx, 1); n != 1 || err != nil {
		t.Fatalf("inclusive attachment limit: %d %v", n, err)
	}
	if _, err := d.store.zipFileCount(ctx, 0); !errors.Is(err, ErrTooLarge) {
		t.Fatalf("overflow did not fail: %v", err)
	} else {
		w := httptest.NewRecorder()
		(&server{}).zipError(w, err)
		assertStatus(t, w, 413)
	}
	if _, err := d.store.db.Exec(`INSERT INTO retractions(message_id) VALUES(?)`, d.file.ID); err != nil {
		t.Fatal(err)
	}
	if n, err := d.store.zipFileCount(ctx, 0); n != 0 || err != nil {
		t.Fatalf("counted a pending recall: %d %v", n, err)
	}
}

func TestZIPChangeStopsBeforeNextPageOrOriginal(t *testing.T) {
	for _, mode := range []string{"page", "file"} {
		t.Run(mode, func(t *testing.T) {
			h, s := newRawTestApp(t, false)
			d := joinEditDevice(t, h, "Peer")
			ctx := t.Context()
			const marker = "not on the wire"
			var target Message
			var err error
			if mode == "file" {
				for _, body := range []string{strings.Repeat("first", zipBufferSize), strings.Repeat(marker, 1024)} {
					target, err = s.CreateFile(ctx, "Sender", "same.txt", "text/plain", strings.NewReader(body))
					if err != nil {
						t.Fatal(err)
					}
				}
			} else {
				for i := range zipTranscriptPage + 1 {
					body := "first page"
					if i == 0 {
						body = strings.Repeat("x", MaxTextBytes)
					} else if i == zipTranscriptPage {
						body = strings.Repeat(marker, 1024)
					}
					target, err = s.CreateText(ctx, "Sender", body)
					if err != nil {
						t.Fatal(err)
					}
				}
			}
			u, _ := zipURL(t, h, d.Token)
			w := httptest.NewRecorder()
			hook := &zipTestWriter{ResponseWriter: w}
			hook.afterWrite = func(_ []byte) {
				hook.afterWrite = nil
				if _, err := s.setFavorite(ctx, d.Device.ID, target.ID, true); err != nil {
					t.Fatal(err)
				}
			}
			serveAborted(t, h, hook, httptest.NewRequest(http.MethodGet, "http://localhost"+u, nil))
			if hook.afterWrite != nil || bytes.Contains(w.Body.Bytes(), []byte(marker)) {
				t.Fatal("copied the next page or file after revision invalidation")
			}
		})
	}
}

func TestZIPSealWriteFailure(t *testing.T) {
	d := newDownloadTest(t, strings.Repeat("b", zipBufferSize))
	u, _ := zipURL(t, d, d.phone.Token)
	for _, cause := range []error{nil, io.ErrClosedPipe} {
		w := downloadWriter{ResponseRecorder: httptest.NewRecorder(), write: func(p []byte) (int, error) { return len(p) - 1, cause }}
		serveAborted(t, d, w, httptest.NewRequest(http.MethodGet, "http://localhost"+u, nil))
	}
	assertStatus(t, authenticatedRequest(t, d, http.MethodGet, u, "", ""), 200)
}
