package ferry

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

const upstreamFileLimit = 64 << 20 // The shipped reader's limit, not the server's upload limit.

// Grow a one-byte grouped upload sparsely so both the row and the blob have
// the advertised size without writing MiBs for each pagination fixture.
func upstreamCompatFile(t *testing.T, s *Store, sender Device, size int64) Message {
	t.Helper()
	m, err := s.createBatchFileForDevice(t.Context(), sender, "attachment.bin", "application/octet-stream", clientBatchKey, strings.NewReader("F"))
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Truncate(filepath.Join(s.blobsDir, m.ID+".blob"), size); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`UPDATE messages SET file_size=? WHERE id=?`, size, m.ID); err != nil {
		t.Fatal(err)
	}
	m.File.Size = size
	m.SenderID = sender.ID // as a read returns it
	return m
}

func TestUpstreamDeviceMessagePages(t *testing.T) {
	h, s := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Mac")
	ctx := t.Context()
	text := func(ctx context.Context, value string) Message {
		t.Helper()
		m, err := s.CreateText(ctx, "Peer", value)
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	file := func(size int64) Message { return upstreamCompatFile(t, s, dev.Device, size) }

	// Runs longer than the requested limit both precede the first visible
	// row and separate two visible rows that belong on the same page.
	for range 3 {
		file(upstreamFileLimit + 1)
	}
	boundary := file(upstreamFileLimit)
	for range 3 {
		file(upstreamFileLimit + 1)
	}
	text(addSyntheticRoom(t, s, "Notes"), "named only")
	small := file(1)
	edited := putEdit(t, h, dev, text(ctx, "before"), "corrected", 0)
	normal := text(ctx, "after the files")
	hidden := file(upstreamFileLimit + 1)

	var after, afterRecall int64
	query := func() string { return fmt.Sprintf("?after=%d&after_retraction=%d&limit=2", after, afterRecall) }
	poll := func(q string, wantRecall int64, wantIDs []string, want ...Message) {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", "/api/v1/messages"+q, "", dev.Token)
		assertStatus(t, r, 200)
		assertJSONKeys(t, r.Body.Bytes(), "upstream page", []string{"messages", "next_cursor", "retracted_ids", "next_retraction_cursor"})
		var page struct {
			Messages   []map[string]any `json:"messages"`
			Next       int64            `json:"next_cursor"`
			IDs        []string         `json:"retracted_ids"`
			NextRecall int64            `json:"next_retraction_cursor"`
		}
		decodeResponse(t, r, &page)
		wantNext := after // An empty page must echo the supplied message cursor.
		if len(want) != 0 {
			wantNext = want[len(want)-1].Sequence
		}
		if page.Messages == nil || len(page.Messages) != len(want) || page.Next != wantNext ||
			page.IDs == nil || !slices.Equal(page.IDs, wantIDs) || page.NextRecall != wantRecall {
			t.Fatalf("poll %q: %s (want %d rows, cursor %d, recalls %v at %d)", q, r.Body, len(want), wantNext, wantIDs, wantRecall)
		}
		for i, m := range want {
			// Compare the complete wire object, including the nested file. A
			// modern Message decoder would silently accept fork-only keys.
			row := map[string]any{"id": m.ID, "sequence": float64(m.Sequence), "kind": string(m.Kind), "created_at": m.CreatedAt,
				"sender_kind": string(m.SenderKind), "sender_name": m.SenderName, "is_current_device": m.SenderDeviceID == dev.Device.ID}
			if f := m.File; f != nil {
				row["file"] = map[string]any{"name": f.Name, "media_type": f.MediaType, "download_url": f.DownloadURL, "size": float64(f.Size)}
			} else {
				row["text"] = *m.Text
			}
			if !reflect.DeepEqual(page.Messages[i], row) {
				t.Fatalf("poll %q row %d: got %v, want %v", q, i, page.Messages[i], row)
			}
		}
		after, afterRecall = page.Next, page.NextRecall
	}
	poll(query(), 0, nil, boundary, small)
	poll(query(), 0, nil, edited, normal)
	if err := s.RetractMessage(ctx, dev.Device.ID, normal.ID); err != nil {
		t.Fatal(err)
	}
	poll(query(), 1, []string{normal.ID}) // Only a hidden file remains past after; still deliver the recall.
	later := text(ctx, "new since the empty page")
	poll(query(), 1, nil, later)
	poll("", 1, []string{normal.ID}, boundary, small, edited, later)

	stored, blob, err := s.OpenFile(ctx, hidden.ID)
	if err != nil {
		t.Fatal(err)
	}
	defer blob.Close()
	var marker [1]byte
	if _, err := blob.ReadAt(marker[:], 0); err != nil || marker[0] != 'F' || *stored.File != *hidden.File || stored.BatchID != hidden.BatchID {
		t.Fatalf("compatibility read changed the hidden file: %+v, marker %q, err %v", stored.File, marker, err)
	}
}

func TestUpstreamCompatibilityDoesNotLimitModernReads(t *testing.T) {
	h, s := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Mac")
	big := upstreamCompatFile(t, s, dev.Device, upstreamFileLimit+1)
	small := upstreamCompatFile(t, s, dev.Device, 1)
	original, err := s.CreateText(t.Context(), "Peer", "before")
	if err != nil {
		t.Fatal(err)
	}
	edited := putEdit(t, h, dev, original, "after", 0)
	reader, err := s.createIntegration(t.Context(), dev.Device.ID, "Backup", "read")
	if err != nil {
		t.Fatal(err)
	}
	const messages = "/api/v1/messages"
	const oldQuery = "?after=0&after_retraction=0&limit=3"
	// First project this very same archive. Hiding fields on the wire must
	// not erase the stored batch of a visible file or the text's edit record.
	assertStatus(t, authenticatedRequest(t, h, "GET", messages+oldQuery, "", dev.Token), 200)
	for _, m := range []*Message{&big, &small} {
		m.SenderDeviceID, m.IsCurrentDevice = "", true // As represented on the wire.
	}
	for _, tc := range []struct {
		name, path, token string
	}{
		{"explicit Default", "/api/v1/timelines/default/messages" + oldQuery, dev.Token},
		{"live only", messages + oldQuery + "&live_only=1", dev.Token},
		{"edit cursor", messages + oldQuery + "&after_edit=0", dev.Token},
		{"favorite cursor", messages + oldQuery + "&after_favorite=0", dev.Token},
		{"history", messages + "?history=timeline", dev.Token},
		{"integration", messages + oldQuery, reader.Token},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := authenticatedRequest(t, h, "GET", tc.path, "", tc.token)
			assertStatus(t, r, 200)
			var page messagePage
			decodeResponse(t, r, &page)
			want := []Message{big, small, edited}
			if tc.name == "history" {
				slices.Reverse(want)
			}
			if !reflect.DeepEqual(page.Messages, want) {
				t.Fatalf("%s: expected original size %d, batch %q and edit %d by %q; got %s", tc.path, big.File.Size, big.BatchID, edited.EditSequence, edited.EditedBy, r.Body)
			}
		})
	}
}
