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
// advertised size without writing MiBs for each fixture. Today's Server
// never stores a file over 64 MiB; this stands in for a later one that does.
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
