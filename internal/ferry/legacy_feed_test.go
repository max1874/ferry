package ferry

import (
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

// Grow a one-byte upload sparsely so the row and the blob both have the
// advertised size without writing MiBs for each fixture.
func legacyFeedFile(t *testing.T, store *Store, sender Device, size int64) Message {
	t.Helper()
	message, err := store.CreateFileForDevice(t.Context(), sender, "attachment.bin", "application/octet-stream", strings.NewReader("F"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(filepath.Join(store.blobsDir, message.ID+".blob"), size); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE messages SET file_size = ? WHERE id = ?`, size, message.ID); err != nil {
		t.Fatal(err)
	}
	message.File.Size = size
	return message
}

func TestLegacyFeedPagesPastFilesReleasedClientsReject(t *testing.T) {
	handler, store := newRawTestApp(t, false)
	device := decodeClaim(t, requestJSON(t, handler, http.MethodPost, "/api/v1/access/join", `{"device_name":"Mac","password":""}`))
	ctx := t.Context()
	text := func(value string) Message {
		t.Helper()
		message, err := store.CreateText(ctx, "Peer", value)
		if err != nil {
			t.Fatal(err)
		}
		return message
	}
	file := func(size int64) Message { return legacyFeedFile(t, store, device.Device, size) }

	// Runs longer than the page limit both precede the first readable row and
	// separate two readable rows that belong on the same page.
	for range 3 {
		file(legacyMaxFileBytes + 1)
	}
	boundary := file(legacyMaxFileBytes)
	for range 3 {
		file(legacyMaxFileBytes + 1)
	}
	small := file(1)
	first := text("first after the files")
	recalled := text("recalled later")
	hidden := file(legacyMaxFileBytes + 1)

	var after, afterRecall int64
	query := func() string { return fmt.Sprintf("?after=%d&after_retraction=%d&limit=2", after, afterRecall) }
	poll := func(q string, wantRecall int64, wantIDs []string, want ...Message) {
		t.Helper()
		response := authenticatedRequest(t, handler, http.MethodGet, "/api/v1/messages"+q, "", device.Token)
		assertStatus(t, response, http.StatusOK)
		assertJSONKeys(t, response.Body.Bytes(), "legacy page", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor"})
		var page struct {
			Messages   []map[string]any `json:"messages"`
			Next       int64            `json:"next_cursor"`
			IDs        []string         `json:"retracted_ids"`
			NextRecall int64            `json:"next_retraction_cursor"`
		}
		decodeResponse(t, response, &page)
		wantNext := after // An empty page echoes the supplied message cursor.
		if len(want) != 0 {
			wantNext = want[len(want)-1].Sequence
		}
		if page.Messages == nil || len(page.Messages) != len(want) || page.Next != wantNext ||
			page.IDs == nil || !slices.Equal(page.IDs, wantIDs) || page.NextRecall != wantRecall {
			t.Fatalf("poll %q: %s (want %d rows, cursor %d, recalls %v at %d)", q, response.Body, len(want), wantNext, wantIDs, wantRecall)
		}
		for index, message := range want {
			// Compare the complete wire object, nested file included: a Message
			// decoder would silently accept fields released clients don't know.
			row := map[string]any{"id": message.ID, "sequence": float64(message.Sequence), "kind": string(message.Kind),
				"created_at": message.CreatedAt, "sender_kind": string(message.SenderKind), "sender_name": message.SenderName,
				"is_current_device": message.SenderDeviceID == device.Device.ID}
			if f := message.File; f != nil {
				row["file"] = map[string]any{"name": f.Name, "media_type": f.MediaType, "size": float64(f.Size), "download_url": f.DownloadURL}
			} else {
				row["text"] = *message.Text
			}
			if !reflect.DeepEqual(page.Messages[index], row) {
				t.Fatalf("poll %q row %d: got %v, want %v", q, index, page.Messages[index], row)
			}
		}
		after, afterRecall = page.Next, page.NextRecall
	}

	poll(query(), 0, nil, boundary, small)
	poll(query(), 0, nil, first, recalled)
	if err := store.RetractMessage(ctx, device.Device.ID, recalled.ID); err != nil {
		t.Fatal(err)
	}
	// Only an unreadable file is left past the cursor; the recall still arrives.
	poll(query(), 1, []string{recalled.ID})
	later := text("new since the empty page")
	poll(query(), 1, nil, later)
	after, afterRecall = 0, 0
	poll("", 1, []string{recalled.ID}, boundary, small, first, later)

	// The feed hides rows; it never changes them.
	var size int64
	if err := store.db.QueryRow(`SELECT file_size FROM messages WHERE id = ?`, hidden.ID).Scan(&size); err != nil || size != hidden.File.Size {
		t.Fatalf("hidden file row: size %d, err %v", size, err)
	}
	if info, err := os.Stat(filepath.Join(store.blobsDir, hidden.ID+".blob")); err != nil || info.Size() != hidden.File.Size {
		t.Fatalf("hidden file blob: %v, err %v", info, err)
	}
}

// Page size can change between polls. A released client stops at a short page,
// so concatenating the pages must give every readable message exactly once.
func TestLegacyFeedIsIndependentOfPageBoundaries(t *testing.T) {
	store := openTestStore(t)
	ctx := t.Context()
	_, hash, err := newDeviceToken()
	if err != nil {
		t.Fatal(err)
	}
	device, err := store.CreateDevice(ctx, "reader", hash)
	if err != nil {
		t.Fatal(err)
	}

	var readable []Message
	cursors := []int64{0}
	for _, kind := range "xxxtxfxxfttxxtx" {
		var message Message
		switch kind {
		case 'x':
			message = legacyFeedFile(t, store, device, legacyMaxFileBytes+1)
		case 'f':
			message = legacyFeedFile(t, store, device, legacyMaxFileBytes)
		case 't':
			message, err = store.CreateText(ctx, "Peer", "hello")
			if err != nil {
				t.Fatal(err)
			}
		}
		cursors = append(cursors, message.Sequence)
		if kind != 'x' {
			readable = append(readable, message)
		}
	}

	for _, cursor := range cursors {
		for limit := 1; limit <= len(readable)+1; limit++ {
			rows, next, err := store.listLegacyMessages(ctx, device.ID, cursor, limit)
			if err != nil {
				t.Fatal(err)
			}
			var got, want []string
			wantNext := cursor
			for _, message := range readable {
				if message.Sequence > cursor && len(want) < limit {
					want = append(want, message.ID)
					wantNext = message.Sequence
				}
			}
			for _, row := range rows {
				got = append(got, row.ID)
			}
			if !slices.Equal(got, want) || next != wantNext {
				t.Fatalf("after %d limit %d: got %v at %d, want %v at %d", cursor, limit, got, next, want, wantNext)
			}
		}
	}
}

func TestModernFeedOptInIncludesLargeFilesAndValidatesCursor(t *testing.T) {
	h, store := newRawTestApp(t, false)
	owner := joinTestDevice(t, h, "Owner")
	large := legacyFeedFile(t, store, owner.Device, legacyMaxFileBytes+1)
	w := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?after_edit=7&limit=1", "", owner.Token)
	assertStatus(t, w, http.StatusOK)
	assertJSONKeys(t, w.Body.Bytes(), "modern page", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor", "edited_messages", "next_edit_cursor"})
	var page struct {
		Messages []Message `json:"messages"`
		Next     int64     `json:"next_cursor"`
		Edits    []Message `json:"edited_messages"`
		NextEdit int64     `json:"next_edit_cursor"`
	}
	decodeResponse(t, w, &page)
	if len(page.Messages) != 1 || page.Messages[0].ID != large.ID || !page.Messages[0].IsCurrentDevice || page.Next != large.Sequence || page.Edits == nil || len(page.Edits) != 0 || page.NextEdit != 7 {
		t.Fatalf("modern page = %s", w.Body)
	}
	for _, query := range []string{"after_edit=", "after_edit=-1", "after_edit=no", "after_edit=0&after_edit=1", "after_edit=9223372036854775808"} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?"+query, "", owner.Token), http.StatusBadRequest)
	}
}
