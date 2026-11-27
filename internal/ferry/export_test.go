package ferry

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"reflect"
	"regexp"
	"strings"
	"testing"
)

func newExportTestTimeline(t *testing.T, h http.Handler, token, name string) string {
	t.Helper()
	w := authenticatedRequest(t, h, http.MethodPost, "/api/v1/timelines", fmt.Sprintf(`{"name":%q}`, name), token)
	assertStatus(t, w, http.StatusCreated)
	var timeline struct{ ID, Name string }
	decodeResponse(t, w, &timeline)
	if !validID(timeline.ID) || timeline.Name != name {
		t.Fatalf("invalid timeline: %+v", timeline)
	}
	return timeline.ID
}

func getExport(t *testing.T, h http.Handler, token, query string) exportPage {
	t.Helper()
	return getExportAt(t, h, token, "/api/v1/export", query)
}

func getExportAt(t *testing.T, h http.Handler, token, endpoint, query string) exportPage {
	t.Helper()
	r := authenticatedRequest(t, h, http.MethodGet, endpoint+"?"+query, "", token)
	assertStatus(t, r, 200)
	if r.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("export must not be cached")
	}
	assertJSONKeys(t, r.Body.Bytes(), "export page", []string{"archive_id", "revision", "items", "next_cursor", "has_more"})
	var page exportPage
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&page); err != nil {
		t.Fatal(err)
	}
	if !validID(page.ArchiveID) || !regexp.MustCompile(`^[A-Za-z0-9_-]+$`).MatchString(page.Revision) || page.Items == nil {
		t.Fatalf("invalid archive identity, revision or item list: %#v", page)
	}
	return page
}

func assertExportChanged(t *testing.T, h http.Handler, token string, last exportPage) {
	t.Helper()
	url := fmt.Sprintf("/api/v1/export?after=%d&limit=2&revision=%s", last.NextCursor, last.Revision)
	r := authenticatedRequest(t, h, http.MethodGet, url, "", token)
	assertStatus(t, r, 409)
	if code := errorCode(t, r); code != "export_changed" {
		t.Fatalf("stale export: %s", code)
	}
	assertJSONKeys(t, r.Body.Bytes(), "stale page", []string{"error"})
}

func TestExportPaginationAndDirectoryContents(t *testing.T) {
	h, store := newRawTestApp(t, false)
	author, editor := joinEditDevice(t, h, "Author Mac"), joinEditDevice(t, h, "Peer Android")
	ctx := t.Context()
	text, err := store.CreateTextForDevice(ctx, author.Device, "superseded draft")
	if err != nil {
		t.Fatal(err)
	}
	const hostile = "CON:re\"port?|*<>\u202e. "
	var files []Message
	for _, body := range []string{"", "original bytes\x00\xff"} {
		f, err := store.CreateFileForDevice(ctx, author.Device, `..\../`+hostile, "application/octet-stream", strings.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		files = append(files, f)
	}
	removed, err := store.CreateFile(ctx, "Legacy", "removed.txt", "text/plain", strings.NewReader("gone"))
	if err != nil {
		t.Fatal(err)
	}
	legacy, err := store.CreateText(ctx, "Legacy", "still here after a gap")
	if err != nil {
		t.Fatal(err)
	}
	if err := store.RetractMessage(ctx, editor.Device.ID, removed.ID); err != nil {
		t.Fatal(err)
	}
	// Cross-device correction after all the creates. Preserve the full body,
	// including leading/trailing whitespace, not just a timeline preview.
	body := "  改\r\n\n" + strings.Repeat("x", 65000) + "\t\n"
	putEdit(t, h, editor, text, body, 0)
	one := getExport(t, h, author.Token, "after=0&limit=2")
	if len(one.Items) != 2 || !one.HasMore || one.NextCursor != files[0].Sequence {
		t.Fatalf("first page: len=%d, more=%t, next=%d", len(one.Items), one.HasMore, one.NextCursor)
	}
	nextQuery := fmt.Sprintf("after=%d&limit=2&revision=%s", one.NextCursor, one.Revision)
	two := getExport(t, h, editor.Token, nextQuery)
	if len(two.Items) != 2 || two.HasMore || two.NextCursor != legacy.Sequence || two.ArchiveID != one.ArchiveID || two.Revision != one.Revision {
		t.Fatalf("second page: %#v", two)
	}
	items := append(one.Items, two.Items...)
	var entries strings.Builder
	for i, m := range []Message{text, files[0], files[1], legacy} {
		item := items[i]
		if item.ID != m.ID || item.Sequence != m.Sequence {
			t.Fatalf("wrong item %d: %s (%d)", i, item.ID, item.Sequence)
		}
		entries.WriteString(item.Entry)
		if m.File == nil {
			if item.File != nil {
				t.Fatal("file metadata on text")
			}
			continue
		}
		f := item.File
		if f == nil || f.Name != hostile || !strings.HasPrefix(f.Path, "files/"+m.ID+"-") || f.DownloadURL != "/api/v1/files/"+m.ID || f.Size != m.File.Size {
			t.Fatalf("unexpected export file: %#v", f)
		}
		r := authenticatedRequest(t, h, http.MethodGet, f.DownloadURL, "", editor.Token)
		assertStatus(t, r, 200)
		if r.Body.String() != []string{"", "original bytes\x00\xff"}[i-1] {
			t.Fatal("incorrect file bytes")
		}
		assertStatus(t, authenticatedRequest(t, h, http.MethodGet, f.DownloadURL, "", ""), 401)
	}
	if strings.EqualFold(items[1].File.Path, items[2].File.Path) {
		t.Fatal("duplicate display names collided on disk")
	}
	want := "[" + text.CreatedAt + "] Author Mac (edited by Peer Android)\n" + body + "\n\n"
	for i, f := range files {
		want += "[" + f.CreatedAt + "] Author Mac\nFile: " + hostile + "\n" + items[i+1].File.Path + "\n\n"
	}
	want += "[" + legacy.CreatedAt + "] Legacy\n" + *legacy.Text + "\n\n"
	if entries.String() != want {
		t.Fatal("concatenation lost or changed transcript content")
	}
	empty := getExport(t, h, editor.Token, fmt.Sprintf("after=%d&revision=%s", two.NextCursor, one.Revision))
	if empty.HasMore || len(empty.Items) != 0 || empty.NextCursor != two.NextCursor {
		t.Fatalf("unexpected end: %#v", empty)
	}
}

func TestExportScopesRowsCursorsAndRevision(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinEditDevice(t, h, "Author")
	a := newExportTestTimeline(t, h, d.Token, "A")
	endpoint := "/api/v1/timelines/" + a + "/export"
	ctx := withTimeline(t.Context(), a)
	first, err := s.CreateText(ctx, "Sender", "A only")
	if err != nil {
		t.Fatal(err)
	}
	other, err := s.CreateText(t.Context(), "Sender", "default only")
	if err != nil {
		t.Fatal(err)
	}
	last, err := s.CreateFile(ctx, "Sender", "a.txt", "text/plain", strings.NewReader("A file"))
	if err != nil {
		t.Fatal(err)
	}
	legacy := getExport(t, h, d.Token, "")
	if len(legacy.Items) != 1 || legacy.Items[0].ID != other.ID || !reflect.DeepEqual(legacy, getExportAt(t, h, d.Token, "/api/v1/timelines/default/export", "")) {
		t.Fatal("unscoped export was not exactly the default timeline")
	}
	p := getExportAt(t, h, d.Token, endpoint, "limit=1")
	if p.ArchiveID == legacy.ArchiveID || p.Revision == legacy.Revision || len(p.Items) != 1 || p.Items[0].ID != first.ID || !p.HasMore || p.NextCursor != first.Sequence {
		t.Fatalf("incorrect scoped export: %+v", p)
	}
	if _, err := s.EditText(t.Context(), d.Device.ID, other.ID, "edited default", 0); err != nil {
		t.Fatal(err)
	}
	q := getExportAt(t, h, d.Token, endpoint, fmt.Sprintf("limit=1&after=%d&revision=%s", p.NextCursor, p.Revision))
	if q.Revision != p.Revision || q.ArchiveID != p.ArchiveID || len(q.Items) != 1 || q.Items[0].ID != last.ID || q.HasMore || q.NextCursor != last.Sequence || q.Items[0].File == nil || q.Items[0].File.DownloadURL != "/api/v1/files/"+last.ID {
		t.Fatalf("incorrect continuation after sibling edit: %+v", q)
	}
	assertExportChanged(t, h, d.Token, legacy)
	w := authenticatedRequest(t, h, "GET", endpoint+"?revision="+legacy.Revision, "", d.Token)
	assertStatus(t, w, 409)
	if errorCode(t, w) != "export_changed" {
		t.Fatal("accepted another timeline's revision")
	}
}

func TestExportPortablePaths(t *testing.T) {
	h, store := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Mac")
	names := []string{"COM1.txt", "nul", "AUX...", "a:b", "A?B", "...", "📥", strings.Repeat("界", 82) + ".bin", strings.Repeat("s", 250) + ".jpeg"}
	for _, name := range names {
		if _, err := store.CreateFile(t.Context(), "Web", name, "application/octet-stream", strings.NewReader("")); err != nil {
			t.Fatal(err)
		}
	}
	page := getExport(t, h, dev.Token, "")
	if len(page.Items) != len(names) {
		t.Fatalf("got %d files", len(page.Items))
	}
	seen := map[string]bool{}
	portable := regexp.MustCompile(`^[A-Za-z0-9._-]{1,120}$`)
	for i, item := range page.Items {
		f := item.File
		if f == nil || f.Name != names[i] || !strings.Contains(item.Entry, names[i]) || !strings.Contains(item.Entry, f.Path) {
			t.Fatalf("lost original name or exact path: %#v", item)
		}
		suffix, ok := strings.CutPrefix(f.Path, "files/"+item.ID+"-")
		if !ok || !portable.MatchString(suffix) || strings.HasSuffix(suffix, ".") || seen[strings.ToLower(f.Path)] {
			t.Fatalf("unsafe or colliding path: %q", f.Path)
		}
		seen[strings.ToLower(f.Path)] = true
	}
	if !strings.HasSuffix(page.Items[len(names)-1].File.Path, ".jpeg") {
		t.Fatal("truncation lost a useful extension")
	}
}

func TestExportRevisionTracksOnlyVisibleChanges(t *testing.T) {
	h, store := newRawTestApp(t, false)
	ctx := t.Context()
	owner := joinEditDevice(t, h, "Mac")
	initial := getExport(t, h, owner.Token, "")
	peer := joinEditDevice(t, h, "Android")
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/settings/access", `{"password":"must-not-export"}`, peer.Token), 200)
	if !reflect.DeepEqual(initial, getExport(t, h, peer.Token, "revision="+initial.Revision)) {
		t.Fatal("device or access settings changed export")
	}
	m, err := store.CreateTextForDevice(ctx, owner.Device, "original")
	if err != nil {
		t.Fatal(err)
	}
	assertExportChanged(t, h, peer.Token, initial)
	created := getExport(t, h, peer.Token, "")
	putEdit(t, h, peer, m, "fixed", 0)
	assertExportChanged(t, h, peer.Token, created)
	edited := getExport(t, h, owner.Token, "")
	// Intent is durable before unlink completes. Don't expose the row even
	// from a fresh export while it's still physically present in messages.
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id) VALUES (?)`, m.ID); err != nil {
		t.Fatal(err)
	}
	assertExportChanged(t, h, peer.Token, edited)
	gone := getExport(t, h, owner.Token, "")
	if gone.HasMore || len(gone.Items) != 0 || gone.NextCursor != 0 || gone.ArchiveID != initial.ArchiveID {
		t.Fatalf("visible pending recall or lost archive identity: %#v", gone)
	}
	for range 2 {
		if err := store.RetractMessage(ctx, peer.Device.ID, m.ID); err != nil {
			t.Fatal(err)
		}
		if !reflect.DeepEqual(gone, getExport(t, h, peer.Token, "revision="+gone.Revision)) {
			t.Fatal("cleanup or recall retry changed the export")
		}
	}
}

func TestExportPageIsOneSnapshotDuringConcurrentEdits(t *testing.T) {
	dir := t.TempDir()
	ctx := t.Context()
	open := func() *Store {
		t.Helper()
		s, err := OpenStore(ctx, dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.Close() })
		return s
	}
	reader, writer := open(), open() // independent WAL connections
	h := NewHandler(reader, HandlerOptions{})
	dev := joinEditDevice(t, h, "Editor")
	m, err := writer.CreateText(ctx, "Sender", "before")
	if err != nil {
		t.Fatal(err)
	}
	before := getExport(t, h, dev.Token, "")
	for i := range 20 {
		var during exportPage
		var readErr error
		done := make(chan struct{})
		go func() {
			during, readErr = reader.exportPage(ctx, dev.Device.ID, 0, 1, "")
			close(done)
		}()
		m, err = writer.EditText(ctx, dev.Device.ID, m.ID, fmt.Sprintf("edit %d", i), m.EditSequence)
		<-done
		if err != nil || readErr != nil {
			t.Fatalf("write: %v; read: %v", err, readErr)
		}
		after := getExport(t, h, dev.Token, "")
		if before.Revision == after.Revision || (!reflect.DeepEqual(during, before) && !reflect.DeepEqual(during, after)) {
			t.Fatalf("page crossed snapshots during edit %d: %#v", i, during)
		}
		before = after
	}
}

func TestExportEmptyRestartAndDatabaseIdentity(t *testing.T) {
	dir := t.TempDir()
	open := func() (*Store, http.Handler) {
		t.Helper()
		s, err := OpenStore(t.Context(), dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.Close() })
		return s, NewHandler(s, HandlerOptions{})
	}
	s, h := open()
	owner := joinEditDevice(t, h, "iPhone")
	a := getExport(t, h, owner.Token, "after=7")
	if a.HasMore || len(a.Items) != 0 || a.NextCursor != 7 || a.ArchiveID == owner.Device.ID {
		t.Fatalf("wrong empty export: %#v", a)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	_, reopened := open()
	if !reflect.DeepEqual(a, getExport(t, reopened, owner.Token, "after=7&revision="+a.Revision)) {
		t.Fatal("restart changed the archive identity or revision")
	}
	other, _ := newRawTestApp(t, false)
	otherOwner := joinEditDevice(t, other, "iPhone")
	if b := getExport(t, other, otherOwner.Token, ""); b.ArchiveID == a.ArchiveID {
		t.Fatal("fresh databases shared an archive ID")
	}
	assertExportChanged(t, other, otherOwner.Token, a)
}

func TestExportQueryAndCredentialBoundaries(t *testing.T) {
	h, store := newRawTestApp(t, false)
	one, revoked := joinEditDevice(t, h, "One"), joinEditDevice(t, h, "Revoked")
	if err := store.DeleteDevice(t.Context(), one.Device.ID, revoked.Device.ID); err != nil {
		t.Fatal(err)
	}
	for _, token := range []string{"", "malformed", strings.Repeat("A", 43), revoked.Token} {
		r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/export?revision=stale", "", token)
		assertStatus(t, r, 401)
		if errorCode(t, r) != "unauthorized" || r.Header().Get("WWW-Authenticate") != "Bearer" {
			t.Fatal("export bypassed existing authorization handling")
		}
	}
	if _, err := store.exportPage(t.Context(), revoked.Device.ID, 0, 1, "stale"); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("revoked before export read tx: %v", err)
	}
	for _, q := range []string{"after=-1", "after=", "after=0&after=1", "after=9223372036854775808", "limit=0", "limit=201", "limit=no", "revision=", "revision=x&revision=y", "revision=%zz"} {
		r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/export?"+q, "", one.Token)
		assertStatus(t, r, 400)
		if errorCode(t, r) != "invalid_request" {
			t.Fatalf("query %q: %s", q, r.Body.String())
		}
	}
}
