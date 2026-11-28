package ferry

import (
	"errors"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
)

func assertRenameError(t *testing.T, w *httptest.ResponseRecorder, status int, code string) {
	t.Helper()
	assertStatus(t, w, status)
	if got := errorCode(t, w); got != code {
		t.Fatalf("error code = %q, want %q", got, code)
	}
}

func TestTimelineRenamePreservesHistoryAndInvalidatesConfirmation(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := catalogJoin(t, h), catalogJoin(t, h)
	room := catalogCreate(t, h, owner.Token, "Notebook")
	path := catalogPath + "/" + room.ID
	call := func(method, suffix, body string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, h, method, path+suffix, body, peer.Token)
	}
	catalogFile(t, store, owner.Device, defaultTimelineID, "only in Default")
	def := getExport(t, h, owner.Token, "")
	// An intervening send or star must not make the observed name stale.
	assertStatus(t, call("POST", "/messages/text", `{"text":"keep this note"}`), 201)
	file := catalogFile(t, store, owner.Device, room.ID, "keep these bytes")
	assertStatus(t, call("PUT", "/messages/"+file.ID+"/favorite", `{"favorite":true}`), 200)
	dialog := catalogGet(t, h, owner.Token, room.ID)
	before := getExportAt(t, h, owner.Token, path+"/export", "")
	w := call("PATCH", "", `{"expected_name":"Notebook","name":"  NOTEBOOK  "}`)
	assertStatus(t, w, 200)
	assertJSONKeys(t, w.Body.Bytes(), "renamed timeline", []string{"id", "name"})
	var renamed timelineEntry
	decodeResponse(t, w, &renamed)
	if renamed != (timelineEntry{ID: room.ID, Name: "NOTEBOOK"}) || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatalf("rename returned %+v with headers %v", renamed, w.Header())
	}
	current := catalogGet(t, h, owner.Token, room.ID)
	if current.timelineEntry != renamed || current.MessageCount != 2 || current.Revision == dialog.Revision {
		t.Fatalf("detail after rename: %+v; was %+v", current, dialog)
	}
	assertRenameError(t, call("DELETE", "", catalogPhrase("Delete timeline", dialog.Revision)), 409, "timeline_changed")
	assertRenameError(t, call("POST", "/clear", catalogPhrase("Delete all", dialog.Revision)), 409, "timeline_changed")
	assertRenameError(t, call("PATCH", "", `{"expected_name":"Notebook","name":"NOTEBOOK"}`), 409, "timeline_changed")
	assertRenameError(t, call("PATCH", "", `{"expected_name":" NOTEBOOK ","name":"Another"}`), 409, "timeline_changed")
	assertStatus(t, call("PATCH", "", `{"expected_name":"NOTEBOOK","name":"NOTEBOOK"}`), 200)
	if got := catalogGet(t, h, owner.Token, room.ID); got != current {
		t.Fatalf("stale requests or no-op changed timeline: %+v", got)
	}
	after := getExportAt(t, h, owner.Token, path+"/export", "")
	before.Revision = current.Revision // the sole permitted change to the manifest
	if !reflect.DeepEqual(after, before) {
		t.Fatalf("rename changed archive identity or contents: got %+v, want %+v", after, before)
	}
	w = call("GET", "/files/"+file.ID, "")
	assertStatus(t, w, 200)
	if w.Body.String() != "keep these bytes" {
		t.Fatalf("original file URL returned %q", w.Body.String())
	}
	if got := getExport(t, h, owner.Token, ""); !reflect.DeepEqual(got, def) {
		t.Fatalf("rename changed Default: got %+v, want %+v", got, def)
	}
}

func TestTimelineRenameRequestAndNameBoundaries(t *testing.T) {
	h, _ := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	room := catalogCreate(t, h, owner.Token, "Room")
	catalogCreate(t, h, owner.Token, "Études")
	patch := func(id, body string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, h, "PATCH", catalogPath+"/"+id, body, owner.Token)
	}
	before := catalogGet(t, h, owner.Token, room.ID)
	for _, body := range []string{
		`[]`, `null`, `{`, `{"name":"X"}`, `{"expected_name":"Room"}`, `{"name":"X","Expected_name":"Room"}`,
		`{"name":null,"expected_name":"Room"}`, `{"name":"X","expected_name":42}`, `{"name":"X","expected_name":"Room","extra":"x"}`,
		`{"name":"X","expected_name":"Room","expected_name":"Room"}`, `{"name":"X","expected_name":"Room"}{}`,
		`{"name":"  ","expected_name":"Room"}`, `{"name":"X","expected_name":""}`, `{"name":"\tX","expected_name":"Room"}`,
		`{"name":"\ud800","expected_name":"Room"}`, `{"name":"X","expected_name":"` + "\xff" + `"}`, `{"name":"` + strings.Repeat("é", 33) + `","expected_name":"Room"}`,
	} {
		assertRenameError(t, patch(room.ID, body), 400, "invalid_request")
	}
	assertRenameError(t, patch(room.ID, ""), 415, "unsupported_media_type")
	assertRenameError(t, patch(room.ID, `{"name":"`+strings.Repeat("a", 2048)+`","expected_name":"Room"}`), 413, "payload_too_large")
	for _, name := range []string{"  étUDES  ", "dEfAuLt"} {
		assertRenameError(t, patch(room.ID, `{"name":"`+name+`","expected_name":"Room"}`), 409, "timeline_name_taken")
	}
	assertRenameError(t, patch(defaultTimelineID, `{"name":"X","expected_name":"Default"}`), 409, "default_timeline")
	for _, id := range []string{"unknown", strings.Repeat("f", 32)} {
		assertRenameError(t, patch(id, `{"name":"X","expected_name":"Room"}`), 404, "timeline_not_found")
	}
	if got := catalogGet(t, h, owner.Token, room.ID); got != before {
		t.Fatalf("rejection changed timeline: %+v, was %+v", got, before)
	}
	assertStatus(t, patch(room.ID, `{"name":" `+strings.Repeat("é", 32)+` ","expected_name":"Room"}`), 200)
}

func TestTimelineRenameRequiresDeviceAndPermittedOrigin(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := catalogJoin(t, h), catalogJoin(t, h)
	room := catalogCreate(t, h, owner.Token, "Room")
	path := catalogPath + "/" + room.ID
	const body = `{"expected_name":"Room","name":"Renamed"}`
	assertStatus(t, authenticatedRequest(t, h, "PATCH", path, body, ""), 401)
	for _, scope := range []string{"read", "read_write"} {
		token, err := store.createIntegration(t.Context(), owner.Device.ID, scope, scope)
		if err != nil {
			t.Fatal(err)
		}
		assertRenameError(t, authenticatedRequest(t, h, "PATCH", path, body, token.Token), 403, "insufficient_scope")
	}
	if err := store.DeleteDevice(t.Context(), owner.Device.ID, peer.Device.ID); err != nil {
		t.Fatal(err)
	}
	// Model revocation after bearer authentication but before the catalog write.
	if _, err := store.renameTimeline(t.Context(), peer.Device.ID, room.ID, "Revoked", "Room"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked store writer: %v", err)
	}
	assertStatus(t, authenticatedRequest(t, h, "PATCH", path, body, peer.Token), 401)
	for _, origin := range []string{"http://elsewhere.invalid", "http://127.0.0.1"} {
		r := httptest.NewRequest("PATCH", "http://127.0.0.1"+path, strings.NewReader(body))
		r.Header.Set("Authorization", "Bearer "+owner.Token)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, r)
		if origin == "http://127.0.0.1" {
			assertStatus(t, w, 200)
		} else {
			assertRenameError(t, w, 403, "cross_origin_denied")
		}
	}
}

func TestTimelineRenameConcurrentWriters(t *testing.T) {
	ctx, dir := t.Context(), t.TempDir()
	// Independent DB connections exercise the SQLite writer reservation.
	a, b := openIntegrationStore(t, dir), openIntegrationStore(t, dir)
	owner := syntheticDevice(t, a)
	left, err := a.addTimeline(ctx, owner.ID, "Left")
	if err != nil {
		t.Fatal(err)
	}
	right, err := b.addTimeline(ctx, owner.ID, "Right")
	if err != nil {
		t.Fatal(err)
	}
	race := func(roomA, roomB timelineEntry, nameA, nameB string, conflict error) {
		t.Helper()
		start, results := make(chan struct{}), make(chan error, 2)
		run := func(s *Store, target timelineEntry, name string) {
			<-start
			_, err := s.renameTimeline(ctx, owner.ID, target.ID, name, target.Name)
			results <- err
		}
		go run(a, roomA, nameA)
		go run(b, roomB, nameB)
		close(start)
		x, y := <-results, <-results
		if !(x == nil && errors.Is(y, conflict) || y == nil && errors.Is(x, conflict)) {
			t.Fatalf("expected one rename and one %v, got %v and %v", conflict, x, y)
		}
	}
	race(left, left, "First", "Second", errTimelineChanged)
	info, err := a.catalogDetail(ctx, left.ID)
	if err != nil {
		t.Fatal(err)
	}
	race(info.timelineEntry, right, "École", "école", errTimelineNameTaken)
}
