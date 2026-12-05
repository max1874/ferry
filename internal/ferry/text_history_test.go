package ferry

import (
	"fmt"
	"net/http"
	"path/filepath"
	"testing"
)

func readTextHistory(t *testing.T, h http.Handler, token, path string) textHistoryPage {
	t.Helper()
	w := authenticatedRequest(t, h, http.MethodGet, path, "", token)
	assertStatus(t, w, http.StatusOK)
	if w.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("text history must not be cached")
	}
	var page textHistoryPage
	decodeResponse(t, w, &page)
	return page
}

func TestTextHistorySnapshotsPaginationAndRestore(t *testing.T) {
	h, store := newRawTestApp(t, false)
	author, editor := joinTestDevice(t, h, "Author"), joinTestDevice(t, h, "Editor")
	original, err := store.CreateTextForDevice(t.Context(), author.Device, "original")
	if err != nil {
		t.Fatal(err)
	}
	path := "/api/v1/messages/" + original.ID + "/text-history"
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, path, "", ""), http.StatusUnauthorized)
	page := readTextHistory(t, h, editor.Token, path)
	if len(page.Revisions) != 1 || page.Revisions[0].EditSequence != 0 ||
		page.Revisions[0].Text != "original" || page.Revisions[0].EditedAt != original.CreatedAt ||
		page.Revisions[0].EditedBy != author.Device.Name || page.HasMore {
		t.Fatalf("original history: %+v", page)
	}
	first := putEdit(t, h, editor, original, "first edit", 0)
	second := putEdit(t, h, author, original, "second edit", first.EditSequence)
	page = readTextHistory(t, h, editor.Token, path+"?limit=2")
	if page.MessageID != original.ID || page.CurrentEditSequence != second.EditSequence || !page.HasMore ||
		page.NextBefore != first.EditSequence || len(page.Revisions) != 2 ||
		page.Revisions[0].Text != "second edit" || page.Revisions[1].Text != "first edit" ||
		page.Revisions[0].EditedAt == "" || page.Revisions[1].EditedBy != editor.Device.Name {
		t.Fatalf("first history page: %+v", page)
	}
	older := readTextHistory(t, h, editor.Token, fmt.Sprintf("%s?before=%d&limit=2", path, page.NextBefore))
	if len(older.Revisions) != 1 || older.Revisions[0].Text != "original" ||
		older.Revisions[0].EditSequence != 0 || older.HasMore || older.NextBefore != 0 {
		t.Fatalf("older history page: %+v", older)
	}
	// Reading/selecting history never writes. Restoring is an ordinary Save
	// against the current message, retaining every intervening revision.
	putEdit(t, h, editor, original, older.Revisions[0].Text, second.EditSequence)
	page = readTextHistory(t, h, editor.Token, path)
	if len(page.Revisions) != 4 || page.Revisions[0].Text != "original" || page.Revisions[1].Text != "second edit" {
		t.Fatalf("restoration lost history: %+v", page)
	}
	if err := store.setDeviceName(t.Context(), editor.Device.ID, "Shared editor"); err != nil {
		t.Fatal(err)
	}
	page = readTextHistory(t, h, author.Token, path)
	if page.Revisions[0].EditedByDisplayName != "Shared editor" || page.Revisions[2].EditedByDisplayName != "Shared editor" {
		t.Fatalf("historical editor profile: %+v", page)
	}
	for _, query := range []string{"?before=-1", "?limit=0", "?limit=101", "?before=1&before=2", "?other=1"} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodGet, path+query, "", editor.Token), http.StatusBadRequest)
	}
	for _, header := range []string{"X-Ferry-Text-History"} {
		w := authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", editor.Token)
		if w.Header().Get(header) != "1" {
			t.Fatalf("missing capability %s", header)
		}
	}
}

func TestTextHistoryUpgradeKeepsKnownBaselineOnly(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Editor")
	message, err := store.CreateTextForDevice(t.Context(), device.Device, "discarded before upgrade")
	if err != nil {
		t.Fatal(err)
	}
	prior := putEdit(t, h, device, message, "known at upgrade", 0)
	// Simulate an older database: no historical text existed, only the most
	// recent edit metadata. Reopening installs the additive tables.
	if _, err := store.db.Exec(`DROP TABLE message_text_history`); err != nil {
		t.Fatal(err)
	}
	dir := filepath.Dir(store.blobsDir)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	upgraded, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer upgraded.Close()
	if _, err := upgraded.EditText(t.Context(), device.Device.ID, message.ID, "after upgrade", prior.EditSequence); err != nil {
		t.Fatal(err)
	}
	history, err := upgraded.textHistory(t.Context(), message.ID, 0, 100)
	if err != nil || len(history.Revisions) != 2 || history.Revisions[1].Text != "known at upgrade" ||
		history.Revisions[1].EditSequence != prior.EditSequence || history.Revisions[1].EditedAt != "" {
		t.Fatalf("invented history or timestamp: %+v %v", history, err)
	}
}

func TestTextHistoryIsAtomicScopedAndRecalled(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Editor")
	room := catalogCreate(t, h, device.Token, "Notes")
	ctx := withTimeline(t.Context(), room.ID)
	original, err := store.CreateTextForDevice(ctx, device.Device, "original")
	if err != nil {
		t.Fatal(err)
	}
	updated, err := store.EditText(ctx, device.Device.ID, original.ID, "edited", 0)
	if err != nil {
		t.Fatal(err)
	}
	foreign := "/api/v1/messages/" + original.ID
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, foreign+"/text-history", "", device.Token), http.StatusNotFound)
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, foreign+"/text",
		`{"text":"wrong room","expected_edit_sequence":0}`, device.Token), http.StatusNotFound)
	path := catalogPath + "/" + room.ID + "/messages/" + original.ID
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path+"/text",
		`{"text":"stale","expected_edit_sequence":0}`, device.Token), http.StatusConflict)
	page := readTextHistory(t, h, device.Token, path+"/text-history")
	if len(page.Revisions) != 2 || page.CurrentEditSequence != updated.EditSequence || page.Revisions[0].Text != "edited" {
		t.Fatalf("failed edit changed history: %+v", page)
	}
	if _, err := store.db.Exec(`CREATE TRIGGER fail_text_history BEFORE INSERT ON message_text_history
        WHEN NEW.edit_sequence>0 BEGIN SELECT RAISE(ABORT, 'cannot preserve history'); END`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.EditText(ctx, device.Device.ID, original.ID, "must not commit", updated.EditSequence); err == nil {
		t.Fatal("injected history failure should reject the edit")
	}
	m, err := store.messageByID(ctx, original.ID)
	if err != nil || m.EditSequence != updated.EditSequence || *m.Text != "edited" {
		t.Fatalf("partial text/history save: %+v %v", m, err)
	}
	page = readTextHistory(t, h, device.Token, path+"/text-history")
	if len(page.Revisions) != 2 {
		t.Fatalf("rejected edit created a revision: %+v", page)
	}
	if _, err := store.db.Exec(`DROP TRIGGER fail_text_history`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, original.ID, room.ID); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, http.MethodGet, path+"/text-history", "", device.Token), http.StatusNotFound)
	if err := store.RetractMessage(ctx, device.Device.ID, original.ID); err != nil {
		t.Fatal(err)
	}
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM message_text_history WHERE message_id=?`, original.ID)
}
