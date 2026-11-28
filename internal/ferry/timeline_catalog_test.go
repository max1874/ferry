package ferry

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const catalogPath = "/api/v1/timelines"

func catalogJoin(t *testing.T, h http.Handler) claimResponse {
	t.Helper()
	return decodeClaim(t, requestJSON(t, h, "POST", "/api/v1/access/join", `{"device_name":"Catalog test","password":""}`))
}

func catalogCreate(t *testing.T, h http.Handler, token, name string) timelineEntry {
	t.Helper()
	w := authenticatedRequest(t, h, "POST", catalogPath, fmt.Sprintf(`{"name":%q}`, name), token)
	assertStatus(t, w, 201)
	assertJSONKeys(t, w.Body.Bytes(), "timeline", []string{"id", "name"})
	var entry timelineEntry
	decodeResponse(t, w, &entry)
	if !validID(entry.ID) || entry.Name != strings.TrimSpace(name) {
		t.Fatalf("created %+v for name %q", entry, name)
	}
	return entry
}

func catalogGet(t *testing.T, h http.Handler, token, id string) timelineInfo {
	t.Helper()
	return catalogGetDetail(t, h, token, id, false)
}

func catalogGetDetail(t *testing.T, h http.Handler, token, id string, protected bool) timelineInfo {
	t.Helper()
	w := authenticatedRequest(t, h, "GET", catalogPath+"/"+id, "", token)
	assertStatus(t, w, 200)
	keys := []string{"id", "name", "revision", "message_count"}
	if protected {
		keys = append(keys, "protected")
	}
	assertJSONKeys(t, w.Body.Bytes(), "detail", keys)
	var info timelineInfo
	decodeResponse(t, w, &info)
	if info.ID != id || info.Protected != protected || !validID(info.Revision) {
		t.Fatalf("invalid detail: %+v", info)
	}
	return info
}

func catalogPhrase(phrase, revision string) string {
	return fmt.Sprintf(`{"confirmation":%q,"revision":%q}`, phrase, revision)
}

func TestTimelineCatalogNamesAndRequestBoundaries(t *testing.T) {
	h, store := newRawTestApp(t, false)
	claim := catalogJoin(t, h)
	do := func(method, path, body string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, h, method, path, body, claim.Token)
	}
	for _, body := range []string{`null`, `{}`, `{"Name":"x"}`, `{"name":null}`, `{"name":" "}`, `{"name":"a\u0007b"}`, `{"name":"\nroom"}`, `{"name":"\ud800"}`, `{"name":"one","name":"two"}`, `{"name":"x"}{}`, `{"name":"x","id":"default"}`, `{"name":"` + strings.Repeat("é", 33) + `"}`} {
		assertStatus(t, do("POST", catalogPath, body), 400)
	}
	assertStatus(t, do("POST", catalogPath, ""), 415)
	assertStatus(t, do("POST", catalogPath, `{"name":"`+strings.Repeat("a", 2048)+`"}`), 413)
	named := catalogCreate(t, h, claim.Token, "  "+strings.Repeat("É", 32)+"  ")
	assertStatus(t, do("POST", catalogPath, `{"name":"`+strings.Repeat("é", 32)+`"}`), 409)
	assertStatus(t, do("POST", catalogPath, `{"name":"dEfAuLt"}`), 409)
	w := do("GET", catalogPath, "")
	assertStatus(t, w, 200)
	var list struct{ Timelines []timelineEntry }
	decodeResponse(t, w, &list)
	if len(list.Timelines) != 2 || list.Timelines[0] != (timelineEntry{ID: defaultTimelineID, Name: "Default"}) || list.Timelines[1] != named {
		t.Fatalf("unexpected catalog: %+v", list)
	}
	detail := catalogGet(t, h, claim.Token, named.ID)
	var archiveID string
	if err := store.db.QueryRow(`SELECT archive_id FROM timelines WHERE id=?`, named.ID).Scan(&archiveID); err != nil || !validID(archiveID) || archiveID == named.ID || archiveID == detail.Revision || named.ID == detail.Revision {
		t.Fatalf("archive=%q, detail=%+v, err=%v", archiveID, detail, err)
	}
	for _, op := range []struct{ method, suffix, phrase, other string }{
		{"DELETE", "", "Delete timeline", "Delete all"},
		{"POST", "/clear", "Delete all", "Delete timeline"},
	} {
		url := catalogPath + "/" + named.ID + op.suffix
		raw := catalogPhrase(op.phrase, detail.Revision)
		for _, wrong := range []string{op.other, strings.ToLower(op.phrase), strings.Replace(op.phrase, " ", "  ", 1), " " + op.phrase, op.phrase + " "} {
			assertStatus(t, do(op.method, url, catalogPhrase(wrong, detail.Revision)), 400)
		}
		for _, body := range []string{
			strings.Replace(raw, "confirmation", "Confirmation", 1), strings.Replace(raw, detail.Revision, "", 1),
			fmt.Sprintf(`{"confirmation":%q}`, op.phrase), strings.Replace(raw, "}", `,"extra":true}`, 1),
			strings.Replace(raw, "}", fmt.Sprintf(`,"confirmation":%q}`, op.phrase), 1), raw + "{}",
		} {
			assertStatus(t, do(op.method, url, body), 400)
		}
		assertStatus(t, do(op.method, url, ""), 415)
		assertStatus(t, do(op.method, url, catalogPhrase(op.phrase, strings.Repeat("0", 32))), 409)
		for _, absent := range []string{"not-an-id", strings.Repeat("f", 32)} {
			reply := do(op.method, catalogPath+"/"+absent+op.suffix, raw)
			assertStatus(t, reply, 404)
			if code := errorCode(t, reply); code != "timeline_not_found" {
				t.Fatalf("unknown timeline = %q", code)
			}
		}
	}
	def := catalogGet(t, h, claim.Token, "default")
	w = do("DELETE", catalogPath+"/default", catalogPhrase("Delete timeline", def.Revision))
	assertStatus(t, w, 409)
	if code := errorCode(t, w); code != "default_timeline" {
		t.Fatalf("removing Default returned %q", code)
	}
	assertStatus(t, do("POST", catalogPath+"/default/clear", catalogPhrase("Delete all", def.Revision)), 200)
	assertStatus(t, do("POST", catalogPath+"/default/clear", catalogPhrase("Delete all", def.Revision)), 409)
	assertStatus(t, do("DELETE", catalogPath+"/"+named.ID, catalogPhrase("Delete timeline", detail.Revision)), 200)
	assertStatus(t, do("GET", catalogPath+"/"+named.ID, ""), 404)
}

func TestTimelineCatalogCapacityAndRevokedWriter(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, revoked := catalogJoin(t, h), catalogJoin(t, h)
	ctx := t.Context()
	entry := catalogCreate(t, h, owner.Token, "Test")
	info := catalogGet(t, h, owner.Token, entry.ID)
	if err := store.DeleteDevice(ctx, owner.Device.ID, revoked.Device.ID); err != nil {
		t.Fatal(err)
	}
	// Already authenticated requests can finish reading their body after
	// revocation; the store, not just the router, must reject them.
	if _, err := store.addTimeline(ctx, revoked.Device.ID, "Not authorized"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked create: %v", err)
	}
	for _, op := range []struct {
		remove        bool
		phrase, other string
	}{
		{false, "Delete all", "Delete timeline"},
		{true, "Delete timeline", "Delete all"},
	} {
		if _, _, err := store.confirmTimelineRecall(ctx, owner.Device.ID, info.ID, op.other, info.Revision, op.remove); !errors.Is(err, ErrInvalid) {
			t.Fatalf("remove=%t with %q: %v", op.remove, op.other, err)
		}
		if _, _, err := store.confirmTimelineRecall(ctx, revoked.Device.ID, info.ID, op.phrase, info.Revision, op.remove); !errors.Is(err, ErrUnauthorized) {
			t.Fatalf("revoked remove=%t: %v", op.remove, err)
		}
	}
	for i := 2; i < maxTimelines; i++ {
		if _, err := store.addTimeline(ctx, owner.Device.ID, fmt.Sprint(i)); err != nil {
			t.Fatal(err)
		}
	}
	assertStatus(t, authenticatedRequest(t, h, "POST", catalogPath, `{"name":"too many"}`, owner.Token), 409)
	if got := catalogGet(t, h, owner.Token, entry.ID); got != info {
		t.Fatalf("unrelated or rejected write changed timeline: %+v, was %+v", got, info)
	}
}

func catalogFile(t *testing.T, store *Store, device Device, scope, contents string) Message {
	t.Helper()
	m, err := store.CreateFileForDevice(withTimeline(t.Context(), scope), device, "original.txt", "text/plain", strings.NewReader(contents))
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func catalogDBCount(t *testing.T, store *Store, want int, query string, args ...any) {
	t.Helper()
	var got int
	if err := store.db.QueryRow(query, args...).Scan(&got); err != nil || got != want {
		t.Fatalf("%s %v = %d, want %d, err=%v", query, args, got, want, err)
	}
}

func catalogBlob(t *testing.T, store *Store, id, want string) {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(store.blobsDir, id+".blob"))
	if want == "" && errors.Is(err, os.ErrNotExist) {
		return
	}
	if want == "" || string(data) != want || err != nil {
		t.Fatalf("%s.blob = %q, %v, want %q (empty = absent)", id, data, err, want)
	}
}

func TestTimelineCatalogClearEntireHistoryAndPeerMarkers(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner, peer := catalogJoin(t, h), catalogJoin(t, h)
	named := catalogCreate(t, h, owner.Token, "Full history")
	ctx := withTimeline(t.Context(), named.ID)
	old := catalogFile(t, store, owner.Device, named.ID, "old attachment")
	for range 205 { // past both the HTTP page and the cleanup batch boundary
		if _, err := store.CreateText(ctx, "Mac", "pinned snapshot"); err != nil {
			t.Fatal(err)
		}
	}
	dialog := catalogGet(t, h, peer.Token, named.ID)
	if _, err := store.setFavorite(ctx, peer.Device.ID, old.ID, true); err != nil {
		t.Fatal(err)
	}
	clear := func(revision string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, h, "POST", catalogPath+"/"+named.ID+"/clear", catalogPhrase("Delete all", revision), peer.Token)
	}
	assertStatus(t, clear(dialog.Revision), 409)
	dialog = catalogGet(t, h, peer.Token, named.ID)
	foreign := catalogFile(t, store, owner.Device, "default", "untouched")
	// Simulate a pending recall in Default. No operation on named is
	// entitled to finish it, even with a complete and valid intent.
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,'default')`, foreign.ID); err != nil {
		t.Fatal(err)
	}
	def := catalogGet(t, h, owner.Token, "default")
	w := clear(dialog.Revision)
	assertStatus(t, w, 200)
	assertJSONKeys(t, w.Body.Bytes(), "clear", []string{"id", "cleared"})
	var result struct {
		ID      string
		Cleared int64
	}
	decodeResponse(t, w, &result)
	if result.ID != named.ID || result.Cleared != 206 || dialog.MessageCount != 206 {
		t.Fatalf("same snapshot? detail=%+v result=%+v", dialog, result)
	}
	if info := catalogGet(t, h, owner.Token, named.ID); info.MessageCount != 0 || info.Revision == dialog.Revision {
		t.Fatalf("after clear: %+v", info)
	}
	if got := catalogGet(t, h, owner.Token, "default"); got != def {
		t.Fatalf("changed Default: was %+v now %+v", def, got)
	}
	catalogBlob(t, store, foreign.ID, "untouched")
	catalogBlob(t, store, old.ID, "")
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM message_favorites WHERE message_id=?`, old.ID)
	catalogDBCount(t, store, 1, `SELECT COUNT(*) FROM retractions WHERE timeline_id='default' AND sequence IS NULL`)
	seen := map[string]bool{}
	cursor := int64(0)
	for {
		ids, next, err := store.ListRetractions(ctx, cursor, 71)
		if err != nil {
			t.Fatal(err)
		}
		if len(ids) == 0 {
			break
		}
		if next <= cursor {
			t.Fatal("recall cursor did not advance")
		}
		for _, id := range ids {
			if seen[id] || id == foreign.ID {
				t.Fatalf("unexpected recall %q", id)
			}
			seen[id] = true
		}
		cursor = next
	}
	if len(seen) != 206 || !seen[old.ID] {
		t.Fatalf("missing peer recalls: %d", len(seen))
	}
}

func TestTimelineCatalogClearCutoffDoesNotFinishLaterIntents(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	ctx := t.Context()
	before := catalogFile(t, store, owner.Device, "default", "before")
	detail := catalogGet(t, h, owner.Token, "default")
	count, cutoff, err := store.confirmTimelineRecall(ctx, owner.Device.ID, "default", "Delete all", detail.Revision, false)
	if err != nil || count != 1 || cutoff != before.Sequence {
		t.Fatalf("confirm: count=%d cutoff=%d err=%v", count, cutoff, err)
	}
	after := catalogFile(t, store, owner.Device, "default", "future")
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,'default')`, after.ID); err != nil {
		t.Fatal(err)
	}
	if err := store.drainTimelineRecall(ctx, "default", cutoff); err != nil {
		t.Fatal(err)
	}
	catalogBlob(t, store, before.ID, "")
	catalogBlob(t, store, after.ID, "future")
	catalogDBCount(t, store, 1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NULL`, after.ID)
}

func TestTimelineCatalogDeleteFailureAndRestart(t *testing.T) {
	dir := t.TempDir()
	ctx := t.Context()
	open := func() *Store {
		t.Helper()
		store, err := OpenStore(ctx, dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { store.Close() })
		return store
	}
	store := open()
	h := NewHandler(store, HandlerOptions{})
	owner := catalogJoin(t, h)
	named := catalogCreate(t, h, owner.Token, "Deleting")
	foreign := catalogFile(t, store, owner.Device, "default", "foreign original")
	first := catalogFile(t, store, owner.Device, named.ID, "first")
	blocked := catalogFile(t, store, owner.Device, named.ID, "blocked")
	path := filepath.Join(store.blobsDir, blocked.ID+".blob")
	if err := os.Rename(path, path+".aside"); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(filepath.Join(store.blobsDir, foreign.ID+".blob"), path); err != nil {
		t.Fatal(err)
	}
	detail := catalogGet(t, h, owner.Token, named.ID)
	w := authenticatedRequest(t, h, "DELETE", catalogPath+"/"+named.ID, catalogPhrase("Delete timeline", detail.Revision), owner.Token)
	assertStatus(t, w, 500)
	if code := errorCode(t, w); code != "timeline_cleanup_incomplete" {
		t.Fatalf("reported %q for failed physical cleanup", code)
	}
	assertStatus(t, authenticatedRequest(t, h, "GET", catalogPath+"/"+named.ID, "", owner.Token), 404)
	if _, err := store.CreateText(withTimeline(ctx, named.ID), "Late", "must not land"); !errors.Is(err, ErrTimelineNotFound) {
		t.Fatalf("write during failed delete: %v", err)
	}
	catalogDBCount(t, store, 1, `SELECT COUNT(*) FROM retractions WHERE timeline_id=? AND message_id=? AND sequence IS NULL`, named.ID, blocked.ID)
	catalogBlob(t, store, foreign.ID, "foreign original")
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	if damaged, err := OpenStore(ctx, dir); err == nil {
		damaged.Close()
		t.Fatal("restart reported success with unsafe blob still pending")
	}
	if _, err := os.Readlink(path); err != nil {
		t.Fatalf("recall removed unrelated link: %v", err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(path+".aside", path); err != nil {
		t.Fatal(err)
	}
	store = open()
	catalogBlob(t, store, first.ID, "")
	catalogBlob(t, store, blocked.ID, "")
	catalogBlob(t, store, foreign.ID, "foreign original")
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM messages WHERE timeline_id=?`, named.ID)
	catalogDBCount(t, store, 2, `SELECT COUNT(*) FROM retractions WHERE timeline_id=? AND sequence IS NOT NULL`, named.ID)
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM timelines WHERE id=?`, named.ID)
}

func TestTimelineCatalogConfirmIsAllOrNothing(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	named := catalogCreate(t, h, owner.Token, "Atomic")
	file := catalogFile(t, store, owner.Device, named.ID, "valid")
	second := catalogFile(t, store, owner.Device, named.ID, "also valid")
	detail := catalogGet(t, h, owner.Token, named.ID)
	// Simulate a storage fault ignoring one intent after processing the
	// first. Neither a partial mark nor its revision changes may commit.
	_, err := store.db.Exec(fmt.Sprintf(`CREATE TRIGGER skip_test_recall BEFORE INSERT ON retractions
		WHEN NEW.message_id='%s' BEGIN SELECT RAISE(IGNORE); END`, second.ID))
	if err != nil {
		t.Fatal(err)
	}
	for remove, phrase := range map[bool]string{false: "Delete all", true: "Delete timeline"} {
		_, _, err := store.confirmTimelineRecall(t.Context(), owner.Device.ID, named.ID, phrase, detail.Revision, remove)
		if err == nil {
			t.Fatalf("remove=%t: committed an incomplete intent set", remove)
		}
		if got := catalogGet(t, h, owner.Token, named.ID); got != detail {
			t.Fatalf("failed transaction changed live detail: %+v", got)
		}
		catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM retractions WHERE timeline_id=?`, named.ID)
		catalogBlob(t, store, file.ID, "valid")
		catalogBlob(t, store, second.ID, "also valid")
	}
}

func TestTimelineCatalogConcurrentConfirmationsUseOneRevision(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	file := catalogFile(t, store, owner.Device, "default", "original")
	detail := catalogGet(t, h, owner.Token, "default")
	start := make(chan struct{})
	results := make(chan error, 2)
	for range 2 {
		go func() {
			<-start
			count, cutoff, err := store.confirmTimelineRecall(t.Context(), owner.Device.ID, "default", "Delete all", detail.Revision, false)
			if err == nil && (count != 1 || cutoff != file.Sequence) {
				err = fmt.Errorf("unexpected confirmation count=%d cutoff=%d", count, cutoff)
			}
			results <- err
		}()
	}
	close(start)
	a, b := <-results, <-results
	if !(a == nil && errors.Is(b, errTimelineChanged) || b == nil && errors.Is(a, errTimelineChanged)) {
		t.Fatalf("one confirmation and one conflict expected: %v, %v", a, b)
	}
}

func TestTimelineCatalogNeverUnlinksByGuessingAnID(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := catalogJoin(t, h)
	named := catalogCreate(t, h, owner.Token, "Mine")
	ctx := t.Context()
	foreign := catalogFile(t, store, owner.Device, "default", "keep this file")
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,'default')`, foreign.ID); err != nil {
		t.Fatal(err)
	}
	if err := store.finishTimelineRetraction(ctx, named.ID, foreign.ID); !errors.Is(err, ErrNotFound) {
		t.Fatalf("finished wrong-scope intent: %v", err)
	}
	catalogBlob(t, store, foreign.ID, "keep this file")
	text, err := store.CreateText(withTimeline(ctx, named.ID), "Mac", "text has no blob")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(store.blobsDir, text.ID+".blob"), []byte("not owned"), 0600); err != nil {
		t.Fatal(err)
	}
	clear := func() *httptest.ResponseRecorder {
		info := catalogGet(t, h, owner.Token, named.ID)
		return authenticatedRequest(t, h, "POST", catalogPath+"/"+named.ID+"/clear", catalogPhrase("Delete all", info.Revision), owner.Token)
	}
	for range 2 { // pending, but still not physically complete on retry
		assertStatus(t, clear(), 500)
		catalogBlob(t, store, text.ID, "not owned")
		catalogDBCount(t, store, 1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NULL`, text.ID)
	}
	if err := os.Remove(filepath.Join(store.blobsDir, text.ID+".blob")); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, clear(), 200)
	// A retry of an already finished intent must not inspect/unlink a file
	// later placed at that path, even in the same scope as the old message.
	if err := os.WriteFile(filepath.Join(store.blobsDir, text.ID+".blob"), []byte("also not owned"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := store.finishTimelineRetraction(context.Background(), named.ID, text.ID); err != nil {
		t.Fatal(err)
	}
	catalogBlob(t, store, text.ID, "also not owned")
}
