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

func TestTimelineRoutesSeparateGlobalAndContentAPIs(t *testing.T) {
	h, _ := newRawTestApp(t, false)
	join := requestJSON(t, h, "POST", "/api/v1/access/join", `{"device_name":"Browser","password":""}`)
	claim := decodeClaim(t, join)
	session := authenticatedRequest(t, h, "GET", "/api/v1/session", "", claim.Token)
	for _, w := range []*httptest.ResponseRecorder{join, session} {
		for _, header := range []string{"X-Ferry-Timelines", "X-Ferry-History"} {
			if got := w.Header().Get(header); got != "1" {
				t.Fatalf("%s capability = %q, want 1", header, got)
			}
		}
	}
	const catalog = "/api/v1/timelines"
	named := authenticatedRequest(t, h, "POST", catalog, `{"name":"Notebook"}`, claim.Token)
	assertStatus(t, named, 201)
	var entry struct{ ID string }
	decodeResponse(t, named, &entry)
	if !validID(entry.ID) {
		t.Fatalf("invalid created ID: %q", entry.ID)
	}
	root := catalog + "/" + entry.ID
	for _, op := range []struct{ method, path string }{
		{"GET", catalog}, {"POST", catalog}, {"GET", root}, {"DELETE", root}, {"POST", root + "/clear"},
		{"GET", root + "/messages"}, {"GET", root + "/search?kind=file"}, {"POST", root + "/messages/text"},
		{"GET", root + "/export"}, {"POST", root + "/export/zip-link"}, {"POST", root + "/export/group-zip-link"},
	} {
		w := requestJSON(t, h, op.method, op.path, "")
		assertStatus(t, w, http.StatusUnauthorized)
		if w.Header().Get("Cache-Control") != "no-store" {
			t.Errorf("cacheable %s %s", op.method, op.path)
		}
	}
	for _, op := range []struct{ method, path string }{
		{"GET", "/session"}, {"GET", "/devices"}, {"PUT", "/settings/access"}, {"POST", "/access/join"},
		{"GET", "/timelines"}, {"GET", "/export/downloads/irrelevant"}, {"GET", "/downloads/irrelevant/status"},
	} {
		w := authenticatedRequest(t, h, op.method, root+op.path, "", claim.Token)
		assertStatus(t, w, http.StatusNotFound)
	}
	for _, id := range []string{"unknown", strings.Repeat("f", 32)} {
		w := authenticatedRequest(t, h, "POST", catalog+"/"+id+"/messages/text", `{"text":"do not send this to Default"}`, claim.Token)
		assertStatus(t, w, 404)
		if code := errorCode(t, w); code != "timeline_not_found" {
			t.Fatalf("unknown scope error = %q", code)
		}
	}
	for _, base := range []string{"/api/v1", catalog + "/default", root} {
		w := authenticatedRequest(t, h, "GET", base+"/messages", "", claim.Token)
		assertStatus(t, w, 200)
		assertBodyContains(t, w, `"messages":[]`)
	}
}

// Remove the timeline after the request has passed the scope check but before
// the individual recall acquires its write transaction.
func TestTimelineRecallRacingRemovalReportsMissingTimeline(t *testing.T) {
	h, store := newRawTestApp(t, false)
	claim := catalogJoin(t, h)
	room := catalogCreate(t, h, claim.Token, "Notebook")
	base := catalogPath + "/" + room.ID
	created := authenticatedRequest(t, h, "POST", base+"/messages/text", `{"text":"note"}`, claim.Token)
	assertStatus(t, created, http.StatusCreated)
	var message Message
	decodeResponse(t, created, &message)
	detail := catalogGet(t, h, claim.Token, room.ID)
	s := &server{store: store, logger: log.New(io.Discard, "", 0), now: time.Now}
	router := newProtectedAPI()
	router.HandleFunc("DELETE /api/v1/timelines/{timeline_id}/messages/{message_id}", s.inTimeline(func(w http.ResponseWriter, r *http.Request) {
		removed := authenticatedRequest(t, h, "DELETE", base, catalogPhrase("Delete timeline", detail.Revision), claim.Token)
		assertStatus(t, removed, http.StatusOK)
		s.retractMessage(w, r)
	}))
	w := authenticatedRequest(t, s.requireBearer(router), "DELETE", base+"/messages/"+message.ID, "", claim.Token)
	assertStatus(t, w, http.StatusNotFound)
	if code := errorCode(t, w); code != "timeline_not_found" {
		t.Fatalf("recall error = %q", code)
	}
}

type pausedUpload struct{ started, release chan struct{} }

func (p pausedUpload) Read([]byte) (int, error) {
	close(p.started)
	<-p.release
	return 0, io.EOF
}

func TestTimelineDeletionWhileUploadingDoesNotPublishElsewhere(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := decodeClaim(t, requestJSON(t, h, "POST", "/api/v1/access/join", `{"device_name":"Laptop","password":""}`))
	const catalog = "/api/v1/timelines"
	created := authenticatedRequest(t, h, "POST", catalog, `{"name":"Work"}`, device.Token)
	assertStatus(t, created, 201)
	var entry struct{ ID, Revision string }
	decodeResponse(t, created, &entry)
	path := catalog + "/" + entry.ID
	detail := authenticatedRequest(t, h, "GET", path, "", device.Token)
	assertStatus(t, detail, 200)
	decodeResponse(t, detail, &entry)
	pause := pausedUpload{make(chan struct{}), make(chan struct{})}
	body := io.MultiReader(strings.NewReader(uploadHeader+strings.Repeat("x", 16<<10)), pause, strings.NewReader("\r\n--test--\r\n"))
	r := httptest.NewRequest("POST", "http://127.0.0.1"+path+"/messages/file", body)
	r.Header.Set("Content-Type", "multipart/form-data; boundary=test")
	r.Header.Set("Authorization", "Bearer "+device.Token)
	done := make(chan *httptest.ResponseRecorder, 1)
	go func() { w := httptest.NewRecorder(); h.ServeHTTP(w, r); done <- w }()
	released := false
	defer func() {
		if !released {
			close(pause.release)
		}
	}()
	select {
	case <-pause.started:
	case w := <-done:
		t.Fatalf("upload ended before deletion: %d %s", w.Code, w.Body.String())
	case <-time.After(10 * time.Second):
		t.Fatal("upload did not start")
	}
	removed := authenticatedRequest(t, h, "DELETE", path, catalogPhrase("Delete timeline", entry.Revision), device.Token)
	assertStatus(t, removed, 200)
	close(pause.release)
	released = true
	select {
	case w := <-done:
		assertStatus(t, w, 404)
		if errorCode(t, w) != "timeline_not_found" {
			t.Fatalf("stale upload: %s", w.Body.String())
		}
	case <-time.After(10 * time.Second):
		t.Fatal("upload did not finish")
	}
	assertNoUpload(t, store)
}
