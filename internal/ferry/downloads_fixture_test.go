package ferry

import (
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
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
