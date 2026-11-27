package ferry

import (
	"context"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"
)

type downloadTest struct {
	http.Handler
	store        *Store
	now          time.Time
	owner, phone claimResponse
	file         Message
}

func newDownloadTest(t *testing.T, body string) *downloadTest {
	t.Helper()
	d := &downloadTest{store: openTestStore(t), now: time.Date(2026, 10, 11, 8, 0, 0, 0, time.UTC)}
	d.Handler = newHandler(d.store, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, func() time.Time { return d.now })
	join := func(name string) claimResponse {
		t.Helper()
		response := requestJSON(t, d, http.MethodPost, "/api/v1/access/join", `{"device_name":"`+name+`","password":""}`)
		assertStatus(t, response, http.StatusCreated)
		return decodeClaim(t, response)
	}
	d.owner, d.phone = join("Owner"), join("Phone")
	file, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, "notes.txt", "text/plain", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	d.file = file
	return d
}

func (d *downloadTest) link(t *testing.T) string {
	t.Helper()
	return d.linkAt(t, d.file.File.DownloadURL+"/link")
}

func (d *downloadTest) linkAt(t *testing.T, endpoint string) string {
	t.Helper()
	response := authenticatedRequest(t, d, http.MethodPost, endpoint, "", d.phone.Token)
	assertStatus(t, response, http.StatusCreated)
	if response.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("link response was cacheable")
	}
	assertJSONKeys(t, response.Body.Bytes(), "download link", []string{"expires_at", "url"})
	var link struct {
		URL       string    `json:"url"`
		ExpiresAt time.Time `json:"expires_at"`
	}
	decodeResponse(t, response, &link)
	if !strings.HasPrefix(link.URL, "/api/v1/downloads/") || !link.ExpiresAt.Equal(d.now.Add(downloadLinkLifetime)) {
		t.Fatal("invalid URL or lifetime")
	}
	return link.URL
}

func (d *downloadTest) status(t *testing.T, url, token string, code int) *httptest.ResponseRecorder {
	t.Helper()
	w := authenticatedRequest(t, d, http.MethodGet, url+"/status", "", token)
	assertStatus(t, w, code)
	if w.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("status response (%d) was cacheable", code)
	}
	if code != http.StatusOK {
		assertJSONKeys(t, w.Body.Bytes(), "denied status", []string{"error"})
	}
	return w
}

func (d *downloadTest) state(t *testing.T, url, want string) {
	t.Helper()
	w := d.status(t, url, d.phone.Token, http.StatusOK)
	assertJSONKeys(t, w.Body.Bytes(), "download status", []string{"state"})
	var result struct{ State string }
	decodeResponse(t, w, &result)
	if result.State != want {
		t.Fatalf("state = %q, want %q", result.State, want)
	}
}

func TestDownloadLinkGrantsOneFileWithoutBearerUntilExpiryOrRevocation(t *testing.T) {
	d := newDownloadTest(t, "ferry file\n")
	text, err := d.store.CreateTextForDevice(t.Context(), d.owner.Device, "hello")
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, d, http.MethodPost, d.file.File.DownloadURL+"/link", "", ""), http.StatusUnauthorized)
	textLink := authenticatedRequest(t, d, http.MethodPost, "/api/v1/files/"+text.ID+"/link", "", d.phone.Token)
	if textLink.Code != http.StatusNotFound || errorCode(t, textLink) != "not_found" {
		t.Fatalf("text message link status = %d, body = %s", textLink.Code, textLink.Body.String())
	}

	url := d.link(t)
	d.state(t, url, "pending")
	d.status(t, url, "", http.StatusUnauthorized)
	foreign := d.status(t, url, d.owner.Token, http.StatusNotFound).Body.String()
	for _, path := range []string{"/api/v1/downloads/not-a-ticket", "/api/v1/downloads/" + strings.Repeat("A", 43)} {
		assertStatus(t, authenticatedRequest(t, d, http.MethodGet, path, "", ""), http.StatusNotFound)
		if d.status(t, path, d.phone.Token, http.StatusNotFound).Body.String() != foreign {
			t.Fatal("foreign status distinguishable from missing ticket")
		}
	}

	head := authenticatedRequest(t, d, http.MethodHead, url, "", "")
	assertStatus(t, head, http.StatusOK)
	if head.Body.Len() != 0 || head.Header().Get("Content-Length") != "11" {
		t.Fatal("HEAD must send file headers but no bytes")
	}
	r := httptest.NewRequest(http.MethodGet, "http://localhost"+url, nil)
	r.Header.Set("Range", "bytes=0-0")
	d.ServeHTTP(httptest.NewRecorder(), r)
	d.state(t, url, "pending")
	download := authenticatedRequest(t, d, http.MethodGet, url, "", "")
	assertStatus(t, download, http.StatusOK)
	if download.Body.String() != "ferry file\n" {
		t.Fatalf("download body = %q", download.Body.String())
	}
	if disposition := download.Header().Get("Content-Disposition"); !strings.HasPrefix(disposition, "attachment") || !strings.Contains(disposition, "notes.txt") {
		t.Fatalf("Content-Disposition = %q", disposition)
	}
	if download.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("download response was cacheable")
	}
	d.state(t, url, "sent")
	d.now = d.now.Add(downloadLinkLifetime - time.Second)
	assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusOK)
	d.now = d.now.Add(time.Second)
	expired := authenticatedRequest(t, d, http.MethodGet, url, "", "")
	if expired.Code != http.StatusNotFound || errorCode(t, expired) != "not_found" {
		t.Fatalf("expired link status = %d, body = %s", expired.Code, expired.Body.String())
	}
	d.status(t, url, d.phone.Token, http.StatusNotFound)
}

func TestScopedDownloadLinkAndIssuerStatus(t *testing.T) {
	d := newDownloadTest(t, "sibling original")
	a := newExportTestTimeline(t, d, d.phone.Token, "A")
	base := "/api/v1/timelines/" + a
	m, err := d.store.CreateFileForDevice(withTimeline(t.Context(), a), d.owner.Device, d.file.File.Name, "text/plain", strings.NewReader("named original"))
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, d, "POST", m.File.DownloadURL+"/link", "", d.phone.Token), 404)
	assertStatus(t, authenticatedRequest(t, d, "POST", base+"/files/"+d.file.ID+"/link", "", d.phone.Token), 404)
	u := d.linkAt(t, base+"/files/"+m.ID+"/link")
	other := d.link(t)
	// A prefixed ticket path isn't an alias. A sibling request must not
	// start a GET or mutate status, even with the issuer's credentials.
	foreign := "/api/v1/timelines/default" + strings.TrimPrefix(u, "/api/v1")
	for _, method := range []string{"HEAD", "GET"} {
		assertStatus(t, authenticatedRequest(t, d, method, foreign, "", d.phone.Token), 404)
		assertStatus(t, authenticatedRequest(t, d, method, foreign+"/status", "", d.phone.Token), 404)
	}
	d.state(t, u, "pending")
	if _, err := d.store.setFavorite(t.Context(), d.owner.Device.ID, d.file.ID, true); err != nil {
		t.Fatal(err)
	}
	// Canonical GET/HEAD status, like the bytes URL, resolves the scope from
	// the grant; unlike the bytes URL it requires the exact issuer's token.
	for _, method := range []string{"HEAD", "GET"} {
		assertStatus(t, authenticatedRequest(t, d, method, u+"/status", "", ""), 401)
		assertStatus(t, authenticatedRequest(t, d, method, u+"/status", "", d.owner.Token), 404)
		w := authenticatedRequest(t, d, method, u+"/status", "", d.phone.Token)
		assertStatus(t, w, 200)
		if method == "HEAD" && w.Body.Len() != 0 {
			t.Fatal("HEAD status returned a body")
		}
	}
	head := authenticatedRequest(t, d, "HEAD", u, "", "")
	assertStatus(t, head, 200)
	d.state(t, u, "pending")
	w := authenticatedRequest(t, d, "GET", u, "", "")
	assertStatus(t, w, 200)
	if w.Body.String() != "named original" {
		t.Fatal("download did not use the issuing scope")
	}
	d.state(t, u, "sent")
	finish := d.holdGET(t, u, nil)
	d.state(t, u, "streaming")
	rev := getExportAt(t, d, d.phone.Token, base+"/export", "").Revision
	assertStatus(t, authenticatedRequest(t, d, "DELETE", base, fmt.Sprintf(`{"confirmation":"Deletar tudo","revision":%q}`, rev), d.owner.Token), 200)
	d.status(t, u, d.phone.Token, 404)
	for _, method := range []string{"HEAD", "GET"} {
		assertStatus(t, authenticatedRequest(t, d, method, u, "", ""), 404)
	}
	finish()
	d.status(t, u, d.phone.Token, 404)
	if w := authenticatedRequest(t, d, "GET", other, "", ""); w.Code != 200 || w.Body.String() != "sibling original" {
		t.Fatal("deleting A broke the independent default ticket")
	}
	d.state(t, other, "sent")
}

type downloadWriter struct {
	*httptest.ResponseRecorder
	write    func([]byte) (int, error)
	flushErr error
}

func (w downloadWriter) Write(p []byte) (int, error) { return w.write(p) }
func (w downloadWriter) FlushError() error           { return w.flushErr }

// holdGET returns only once the handler is inside the real file copy. Release
// waits for its bookkeeping to finish before another status read or clock tick.
func (d *downloadTest) holdGET(t *testing.T, url string, writeErr error) func() {
	t.Helper()
	entered, release, done := make(chan struct{}), make(chan struct{}), make(chan struct{})
	w := downloadWriter{ResponseRecorder: httptest.NewRecorder(), write: func(p []byte) (int, error) {
		close(entered) // the fixture file fits in a single Write
		<-release
		return len(p), writeErr
	}}
	go func() {
		defer close(done)
		d.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "http://localhost"+url, nil))
	}()
	finish := sync.OnceFunc(func() { close(release); <-done })
	t.Cleanup(finish)
	select {
	case <-entered:
	case <-done:
		t.Fatal("GET did not write file")
	}
	return finish
}

func TestDownloadStatusSlowTransferHasSeparateAdmissionAndResultDeadlines(t *testing.T) {
	d := newDownloadTest(t, "slow")
	url := d.link(t)
	d.now = d.now.Add(downloadLinkLifetime - time.Second)
	finish := d.holdGET(t, url, nil)
	d.state(t, url, "streaming")
	d.now = d.now.Add(fileTransferTimeout - time.Second)
	next := d.link(t) // Prunes expired entries, but not this active transfer.
	d.state(t, next, "pending")
	d.state(t, url, "streaming")
	for _, method := range []string{http.MethodGet, http.MethodHead} {
		assertStatus(t, authenticatedRequest(t, d, method, url, "", ""), http.StatusNotFound)
	}
	finish()
	d.state(t, url, "sent")
	assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusNotFound)
	d.now = d.now.Add(downloadResultGrace)
	d.status(t, url, d.phone.Token, http.StatusNotFound)
	d.state(t, next, "pending")
}

func TestDownloadStatusStuckTransferCannotKeepOrReviveExpiredTicket(t *testing.T) {
	d := newDownloadTest(t, "stuck")
	url := d.link(t)
	finish := d.holdGET(t, url, nil)
	d.now = d.now.Add(fileTransferTimeout + downloadResultGrace)
	d.status(t, url, d.phone.Token, http.StatusNotFound)
	finish()
	d.status(t, url, d.phone.Token, http.StatusNotFound)
}

func TestDownloadStatusConcurrentAttempts(t *testing.T) {
	d := newDownloadTest(t, "retry me")
	url := d.link(t)
	finish := d.holdGET(t, url, io.ErrClosedPipe)
	second := d.holdGET(t, url, io.ErrShortWrite)
	second()
	d.state(t, url, "streaming")
	assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusOK)
	d.state(t, url, "streaming") // Successful GET, but a sibling is still writing.
	finish()
	d.state(t, url, "sent") // A late failed sibling cannot erase a completed GET.
	retry := d.holdGET(t, url, nil)
	d.state(t, url, "streaming")
	retry()
	d.state(t, url, "sent")
}

func TestDownloadStatusFailuresAndRetry(t *testing.T) {
	d := newDownloadTest(t, "file")
	for _, mode := range []string{"short write", "full count with error", "cancelled", "flush error"} {
		t.Run(mode, func(t *testing.T) {
			url := d.link(t)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			w := downloadWriter{ResponseRecorder: httptest.NewRecorder(), write: func(p []byte) (int, error) {
				switch mode {
				case "short write":
					return len(p) - 1, nil
				case "full count with error":
					return len(p), io.ErrClosedPipe
				case "cancelled":
					cancel()
				}
				return len(p), nil
			}}
			if mode == "flush error" {
				w.flushErr = io.ErrClosedPipe
			}
			d.ServeHTTP(w, httptest.NewRequestWithContext(ctx, http.MethodGet, "http://localhost"+url, nil))
			d.state(t, url, "failed")
			assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusOK)
			d.state(t, url, "sent")
		})
	}
}

func TestDownloadStatusRequiresExactSizeIncludingZero(t *testing.T) {
	d := newDownloadTest(t, "")
	url := d.link(t)
	assertStatus(t, authenticatedRequest(t, d, http.MethodHead, url, "", ""), http.StatusOK)
	d.state(t, url, "pending")
	assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusOK)
	d.state(t, url, "sent")

	// Truncate during the first write; Copy sees a clean EOF after fewer than
	// the advertised bytes, even though every Write succeeds.
	d = newDownloadTest(t, strings.Repeat("f", 256<<10))
	url = d.link(t)
	w := downloadWriter{ResponseRecorder: httptest.NewRecorder(), write: func(p []byte) (int, error) {
		if err := os.Truncate(filepath.Join(d.store.blobsDir, d.file.ID+".blob"), 0); err != nil {
			t.Fatal(err)
		}
		return len(p), nil
	}}
	d.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "http://localhost"+url, nil))
	d.state(t, url, "failed")
}

func TestDownloadStatusRecallAndRevocationDuringTransfer(t *testing.T) {
	t.Run("recall", func(t *testing.T) {
		d := newDownloadTest(t, "being recalled")
		url := d.link(t)
		finish := d.holdGET(t, url, nil)
		assertStatus(t, authenticatedRequest(t, d, http.MethodDelete, "/api/v1/messages/"+d.file.ID, "", d.owner.Token), http.StatusOK)
		finish()
		d.state(t, url, "failed")
		assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusNotFound)
		d.state(t, url, "failed")
	})
	t.Run("revocation", func(t *testing.T) {
		d := newDownloadTest(t, "revoked")
		url := d.link(t)
		finish := d.holdGET(t, url, nil)
		assertStatus(t, authenticatedRequest(t, d, http.MethodDelete, "/api/v1/devices/"+d.phone.Device.ID, "", d.owner.Token), http.StatusNoContent)
		d.status(t, url, d.phone.Token, http.StatusUnauthorized)
		d.status(t, url, d.owner.Token, http.StatusNotFound)
		assertStatus(t, authenticatedRequest(t, d, http.MethodGet, url, "", ""), http.StatusNotFound)
		finish()
		d.status(t, url, d.phone.Token, http.StatusUnauthorized)
		d.status(t, url, d.owner.Token, http.StatusNotFound)
	})
}
