package ferry

import (
	"context"
	"encoding/json"
	"fmt"
	"net/url"
	"slices"
	"strings"
	"testing"
)

func TestSearchHistory(t *testing.T) {
	h, store := newRawTestApp(t, false)
	author, peer := joinEditDevice(t, h, "Search author"), joinEditDevice(t, h, "Search peer")
	ctx := t.Context()
	text := func(body string) Message {
		t.Helper()
		m, e := store.CreateTextForDevice(ctx, author.Device, body)
		if e != nil {
			t.Fatal(e)
		}
		return m
	}
	file := func(name, mime string) Message {
		t.Helper()
		m, e := store.CreateFileForDevice(ctx, peer.Device, name, mime, strings.NewReader("not searchable file body"))
		if e != nil {
			t.Fatal(e)
		}
		return m
	}
	old := text("discarded version")
	gone := text("σ final")
	pending := text("σ pending")
	doc := file("anexo-ς.TXT", "text/plain")
	image := file("Σ.png", "image/png")
	link := text("Find https://example.test/Σ_%25 or another link")
	putEdit(t, h, peer, old, "São ø Σ · corrected", 0)
	if err := store.RetractMessage(ctx, peer.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	// Simulate a recorded recall intent whose row has not yet been removed.
	if _, err := store.db.ExecContext(ctx, `INSERT INTO retractions(message_id,sequence) VALUES (?, 999)`, pending.ID); err != nil {
		t.Fatal(err)
	}
	// Deliberately make timestamps identical; only creation sequences are cursors.
	if _, err := store.db.ExecContext(ctx, `UPDATE messages SET created_at=?`, old.CreatedAt); err != nil {
		t.Fatal(err)
	}
	get := func(q string, want ...string) messagePage {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", "/api/v1/search?"+q, "", peer.Token)
		assertStatus(t, r, 200)
		if r.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("cacheable search")
		}
		var p messagePage
		if err := json.NewDecoder(r.Body).Decode(&p); err != nil {
			t.Fatal(err)
		}
		if p.Messages == nil {
			t.Fatal("nil results")
		}
		var ids []string
		for _, m := range p.Messages {
			ids = append(ids, m.ID)
			if (m.Kind == KindFile) != m.IsCurrentDevice {
				t.Fatal("incorrect device attribution")
			}
		}
		if !slices.Equal(ids, want) {
			t.Fatalf("%s: got %v want %v", q, ids, want)
		}
		return p
	}
	q := "q=" + url.QueryEscape("  σ  ") + "&limit=2"
	first := get(q, link.ID, image.ID)
	if !first.HasMore || first.NextBefore != image.Sequence {
		t.Fatal("invalid page boundary")
	}
	second := get(q+fmt.Sprint("&before=", first.NextBefore), doc.ID, old.ID)
	if second.HasMore || second.NextBefore != 0 {
		t.Fatal("spurious last page")
	}
	for query, id := range map[string]string{"kind=link": link.ID, "kind=image": image.ID, "kind=file": doc.ID, "q=s%C3%A3o": old.ID, "q=_%25": link.ID, "q=example.test&kind=text": link.ID, "q=ANEXO": doc.ID} {
		get(query, id)
	}
	for _, query := range []string{"q=version", "q=pending", "q=searchable", "q=corrected&kind=file"} {
		get(query)
	}
}

func TestSearchAttachmentKind(t *testing.T) {
	const web = "Voice-2026-01-02T03-04-05-678Z"
	for _, tc := range []struct{ name, mime, want string }{
		{"no suffix", "IMAGE/GIF; version=89a", "gif"},
		{"animation.GiF", "", "gif"},
		{"not-gif.gif", "image/webp", "media"},
		{"clip.gif", "video/mpeg", "media"},
		{"still.HEIC", "application/octet-stream", "media"},
		{"still.jpG", "image/jpeg; bad-parameter", "media"}, // Stored as generic binary.
		{"clip.MOV", "binary/octet-stream", "media"},
		{"clip.AVI", "application/octet-stream", "media"},
		{"page.mp4", "text/html", "document"},
		{"slide.jpg", "application/pdf", "document"},
		{"image.gif.exe", "application/octet-stream", "document"},
		{"archive.zip", "application/zip", "document"},
		{"unknown", "application/octet-stream", "document"},
		{"score.flac", "application/octet-stream", "music"},
		{"no suffix", "audio/aiff", "music"},
		{web + ".m4a", "audio/mp4", "voice"},
		{web + ".ogg", "audio/ogg; codecs=opus", "voice"},
		{web + ".weba", "application/octet-stream", "voice"},
		{"Voice 2026-01-02 03-04-05.m4a", "audio/mp4", "voice"},
		{"voice-0123abcd.m4a", "audio/mp4", "voice"},
		{"voice-0123abcd.m4a", "audio/x-m4a", "voice"},
		{"voice-0123ABCD.m4a", "audio/mp4", "music"},
		{"Voice 2026-1-2 03-04-05.m4a", "audio/mp4", "music"},
		{"take.m4a", "audio/mp4", "music"}, // Web picker fallback preserves the original name.
		{"voice-0123abcd.m4a", "audio/mpeg", "music"},
		{"voice-0123abcd.m4a", "text/plain", "document"},
		{"voice-0123abcd.ogg", "audio/ogg", "music"},
		{"voice-0123abcd-copy.m4a", "audio/mp4", "music"},
		{"Voice memo.m4a", "audio/mp4", "music"},
		{web + ".webm", "audio/webm", "music"},
		{web + ".ogg.mp3", "audio/mpeg", "music"},
	} {
		if got := searchAttachmentKind(tc.name, normalizeMediaType(tc.mime)); got != tc.want {
			t.Errorf("%q (%q): got %s, want %s", tc.name, tc.mime, got, tc.want)
		}
	}
}

func TestSearchScopedAttachmentPages(t *testing.T) {
	h, store := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Reader")
	room := addSyntheticRoom(t, store, "Attachments")
	file := func(ctx context.Context, name, mime string) Message {
		t.Helper()
		m, err := store.CreateFileForDevice(ctx, dev.Device, name, mime, strings.NewReader(""))
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	photo := file(room, "trip.JPG", "application/octet-stream")
	animation := file(room, "loop.png", "image/gif")
	doc := file(room, "notes.pdf", "application/pdf")
	song := file(room, "take.ogg", "audio/ogg")
	voice := file(room, "Voice-2026-01-02T03-04-05-678Z.ogg", "audio/ogg")
	// Put the oldest matching file beyond the first full history page.
	for range 51 {
		if _, err := store.CreateTextForDevice(room, dev.Device, "trip.JPG"); err != nil {
			t.Fatal(err)
		}
	}
	clip := file(room, "trip.mov", "video/quicktime")
	gone := file(room, "recalled.jpg", "image/jpeg")
	if err := store.RetractMessage(room, dev.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	pending := file(room, "pending.jpg", "image/jpeg")
	if _, err := store.db.ExecContext(room, `INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, pending.ID, timelineID(room)); err != nil {
		t.Fatal(err)
	}
	foreign := file(t.Context(), "trip.mov", "video/quicktime")
	get := func(route, query string, next int64, want ...string) {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", route+"/search?"+query, "", dev.Token)
		assertStatus(t, r, 200)
		var p messagePage
		decodeResponse(t, r, &p)
		var ids []string
		for _, m := range p.Messages {
			ids = append(ids, m.ID)
		}
		if !slices.Equal(ids, want) || p.NextBefore != next || p.HasMore != (next != 0) {
			t.Fatalf("%s %s: got %v, next=%d, more=%t; want %v, next=%d", route, query, ids, p.NextBefore, p.HasMore, want, next)
		}
	}
	base := "/api/v1/timelines/" + timelineID(room)
	get(base, "kind=media&limit=1", clip.Sequence, clip.ID)
	get(base, fmt.Sprintf("kind=media&limit=1&before=%d", clip.Sequence), 0, photo.ID)
	get(base, "kind=media&q=JpG", 0, photo.ID)
	get(base, "kind=gif", 0, animation.ID)
	get(base, "kind=document", 0, doc.ID)
	get(base, "kind=music", 0, song.ID)
	get(base, "kind=voice", 0, voice.ID)
	// Legacy MIME-only filters still include GIFs as images and generic photos as files.
	get(base, "kind=image", 0, animation.ID)
	get(base, "kind=file", 0, clip.ID, voice.ID, song.ID, doc.ID, photo.ID)
	get("/api/v1", "kind=media", 0, foreign.ID)
	get("/api/v1/timelines/default", "kind=voice", 0)
}

func TestSearchQueryBoundaries(t *testing.T) {
	h, _ := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Search")
	for _, q := range []string{"", "q=+", "q=%FF", "kind=any", "q=x&limit=101", "q=x&limit=0", "q=x&before=-1", "q=x&q=y", "q=a&unknown=b", "q=" + strings.Repeat("%C3%A1", 129)} {
		r := authenticatedRequest(t, h, "GET", "/api/v1/search?"+q, "", dev.Token)
		assertStatus(t, r, 400)
	}
	assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/search?q=x", "", ""), 401)
	assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/search?q="+strings.Repeat("%C3%A1", 128), "", dev.Token), 200)
}
