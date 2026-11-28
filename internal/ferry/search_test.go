package ferry

import (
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
