package ferry

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
)

func saveTextWithDismissals(t *testing.T, h http.Handler, device claimResponse, base string, message Message, text string, urls []string) Message {
	t.Helper()
	body, err := json.Marshal(map[string]any{
		"text": text, "expected_edit_sequence": message.EditSequence, "dismissed_previews": urls,
	})
	if err != nil {
		t.Fatal(err)
	}
	w := authenticatedRequest(t, h, http.MethodPut, base+"/messages/"+message.ID+"/text", string(body), device.Token)
	assertStatus(t, w, http.StatusOK)
	var result Message
	decodeResponse(t, w, &result)
	return result
}

func TestDismissedPreviewsPersistAndCannotReturn(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Editor")
	const firstURL, secondURL = "https://example.com/first", "https://example.com/second"
	text := "(" + firstURL + ") " + secondURL
	original, err := store.CreateTextForDevice(t.Context(), device.Device, text)
	if err != nil {
		t.Fatal(err)
	}
	updated := saveTextWithDismissals(t, h, device, "/api/v1", original, text, []string{firstURL, firstURL})
	if !reflect.DeepEqual(updated.DismissedPreviews, []string{firstURL}) || updated.EditSequence <= 0 {
		t.Fatalf("dismissal result: %+v", updated)
	}
	if err := store.checkPreviewLink(t.Context(), device.Device.ID, original.ID, firstURL); !errors.Is(err, ErrNotFound) {
		t.Fatalf("dismissed link can still be fetched: %v", err)
	}
	if err := store.checkPreviewLink(t.Context(), device.Device.ID, original.ID, secondURL); err != nil {
		t.Fatalf("other preview disappeared: %v", err)
	}
	// An older client omits the new field. Removing/reinserting the URL and
	// restoring old text must never resurrect its dismissed card.
	without := putEdit(t, h, device, original, "no links", updated.EditSequence)
	restored := putEdit(t, h, device, original, text, without.EditSequence)
	if !reflect.DeepEqual(restored.DismissedPreviews, []string{firstURL}) {
		t.Fatalf("ordinary edit discarded dismissals: %+v", restored)
	}
	restored = saveTextWithDismissals(t, h, device, "/api/v1", restored, text, []string{})
	if !reflect.DeepEqual(restored.DismissedPreviews, []string{firstURL}) {
		t.Fatal("empty dismissal list resurrected a preview")
	}
	modern := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?after_edit=0", "", device.Token)
	assertStatus(t, modern, http.StatusOK)
	assertBodyContains(t, modern, `"dismissed_previews":["https://example.com/first"]`)
	legacy := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages", "", device.Token)
	if strings.Contains(legacy.Body.String(), "dismissed_previews") {
		t.Fatal("new field leaked into the closed legacy feed")
	}
	w := authenticatedRequest(t, h, http.MethodGet, "/api/v1/session", "", device.Token)
	if w.Header().Get("X-Ferry-Preview-Dismissal") != "1" {
		t.Fatal("missing preview dismissal capability")
	}
	dir := filepath.Dir(store.blobsDir)
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	messages, _, err := reopened.ListMessages(t.Context(), 0, 10)
	if err != nil || len(messages) != 1 || !reflect.DeepEqual(messages[0].DismissedPreviews, []string{firstURL}) {
		t.Fatalf("restart lost dismissals: %+v %v", messages, err)
	}
}

func TestDismissedPreviewsAreAtomicScopedAndRecalled(t *testing.T) {
	h, store := newRawTestApp(t, false)
	device := joinTestDevice(t, h, "Editor")
	room := catalogCreate(t, h, device.Token, "Notes")
	base := catalogPath + "/" + room.ID
	ctx := withTimeline(t.Context(), room.ID)
	const link = "https://example.com/page"
	original, err := store.CreateTextForDevice(ctx, device.Device, link)
	if err != nil {
		t.Fatal(err)
	}
	updated := saveTextWithDismissals(t, h, device, base, original, link, []string{link})
	foreign := "/api/v1/messages/" + original.ID
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, foreign+"/text",
		`{"text":"wrong room","expected_edit_sequence":0,"dismissed_previews":[]}`, device.Token), http.StatusNotFound)
	path := base + "/messages/" + original.ID
	stale := fmt.Sprintf(`{"text":"stale","expected_edit_sequence":0,"dismissed_previews":[%q]}`, link)
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path+"/text", stale, device.Token), http.StatusConflict)
	for _, value := range []string{"null", `"url"`, "true", "[null]", `["javascript:alert(1)"]`,
		`["https://example.com/not-in-message"]`, `["https://example.com/\ud800"]`} {
		body := fmt.Sprintf(`{"text":"changed","expected_edit_sequence":%d,"dismissed_previews":%s}`, updated.EditSequence, value)
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, path+"/text", body, device.Token), http.StatusBadRequest)
	}
	if _, err := store.db.Exec(`CREATE TRIGGER fail_preview_edit BEFORE UPDATE OF text_body ON messages
		BEGIN SELECT RAISE(ABORT, 'cannot update text'); END`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.editTextWithPreviews(ctx, device.Device.ID, original.ID, link+" https://example.com/new", updated.EditSequence,
		[]string{"https://example.com/new"}); err == nil {
		t.Fatal("injected failure should reject the edit")
	}
	m, err := store.messageByID(ctx, original.ID)
	if err != nil || m.EditSequence != updated.EditSequence || *m.Text != link || !reflect.DeepEqual(m.DismissedPreviews, []string{link}) {
		t.Fatalf("partial text/dismissal save: %+v %v", m, err)
	}
	if _, err := store.db.Exec(`DROP TRIGGER fail_preview_edit`); err != nil {
		t.Fatal(err)
	}
	// A durable recall intent rejects edits before physical cleanup.
	if _, err := store.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, original.ID, room.ID); err != nil {
		t.Fatal(err)
	}
	if _, err := store.editTextWithPreviews(ctx, device.Device.ID, original.ID, link, updated.EditSequence, nil); !errors.Is(err, ErrNotFound) {
		t.Fatalf("pending recall remains editable: %v", err)
	}
	if err := store.RetractMessage(ctx, device.Device.ID, original.ID); err != nil {
		t.Fatal(err)
	}
	catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM message_dismissed_previews WHERE message_id=?`, original.ID)
}
