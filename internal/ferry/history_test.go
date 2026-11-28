package ferry

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestHistorySnapshotAndForwardHandoff(t *testing.T) {
	h, s := newRawTestApp(t, false)
	a, b := joinEditDevice(t, h, "Mac"), joinEditDevice(t, h, "Phone")
	ctx, room := t.Context(), addSyntheticRoom(t, s, "Notes")
	text := func(ctx context.Context, device Device, value string) Message {
		t.Helper()
		m, err := s.CreateTextForDevice(ctx, device, value)
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	star := func(ctx context.Context, m Message, value bool) favoriteChange {
		t.Helper()
		c, err := s.setFavorite(ctx, a.Device.ID, m.ID, value)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	edit := func(ctx context.Context, m Message, value string) Message {
		t.Helper()
		e, err := s.EditText(ctx, a.Device.ID, m.ID, value, m.EditSequence)
		if err != nil {
			t.Fatal(err)
		}
		return e
	}
	recall := func(ctx context.Context, m Message) {
		t.Helper()
		if err := s.RetractMessage(ctx, a.Device.ID, m.ID); err != nil {
			t.Fatal(err)
		}
	}
	get := func(path string, want ...Message) historyPage {
		t.Helper()
		w := authenticatedRequest(t, h, "GET", path, "", b.Token)
		assertStatus(t, w, 200)
		assertJSONKeys(t, w.Body.Bytes(), path, []string{"messages", "favorite_changes", "has_more", "next_before", "next_cursor", "next_edit_cursor", "next_favorite_cursor", "next_retraction_cursor", "next_tag_cursor", "tags_revision"})
		var page historyPage
		decodeResponse(t, w, &page)
		if page.Messages == nil || page.FavoriteChanges == nil || len(page.Messages) != len(want) || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("unexpected page at %s: %+v", path, page)
		}
		for i, m := range page.Messages {
			if m.ID != want[i].ID || m.IsCurrentDevice != (want[i].SenderDeviceID == b.Device.ID) ||
				m.EditSequence != want[i].EditSequence || m.EditedBy != want[i].EditedBy ||
				(want[i].Text != nil && (m.Text == nil || *m.Text != *want[i].Text)) ||
				(want[i].File != nil && (m.File == nil || *m.File != *want[i].File)) {
				t.Fatalf("%s[%d] = %+v, want %+v", path, i, m, want[i])
			}
		}
		return page
	}
	const base = "/api/v1/messages?history="
	roomBase := "/api/v1/timelines/" + timelineID(room) + "/messages?history="
	old := edit(ctx, text(ctx, b.Device, "original"), "corrected old match")
	file, err := s.CreateFileForDevice(ctx, a.Device, "match.txt", "text/plain", strings.NewReader("contents"))
	if err != nil {
		t.Fatal(err)
	}
	fileStar, oldStar := star(ctx, file, true), star(ctx, old, true) // reverse creation order
	pending := text(ctx, a.Device, "pending match")
	star(ctx, pending, true)
	if _, err := s.db.Exec(`INSERT INTO retractions(message_id) VALUES (?)`, pending.ID); err != nil {
		t.Fatal(err)
	}
	middle, latest := text(ctx, a.Device, "middle"), text(ctx, b.Device, "latest")
	star(ctx, latest, true)
	unstar := star(ctx, latest, false)
	gone := edit(ctx, text(ctx, a.Device, "later recalled"), "last edit before recall")
	goneStar := star(ctx, gone, true)
	recall(ctx, gone)

	// All three cascade-deleted maxima still bound the initial forward feed.
	wantCursors := historyCursors{NextCursor: gone.Sequence, NextEditCursor: gone.EditSequence, NextFavoriteCursor: goneStar.Sequence, NextRetractionCursor: 1}
	named := text(room, a.Device, "named match")
	namedStar := star(room, named, true)
	foreign := edit(room, text(room, a.Device, "named gone"), "updated")
	recall(room, foreign)
	first := get(base+"timeline&limit=2", latest, middle)
	if first.historyCursors != wantCursors || !first.HasMore || first.NextBefore != middle.Sequence || !slices.Equal(first.FavoriteChanges, []favoriteChange{unstar}) {
		t.Fatalf("initial snapshot: %+v", first)
	}
	if alias := get("/api/v1/timelines/default/messages?history=timeline&limit=2", latest, middle); alias.historyCursors != wantCursors {
		t.Fatalf("Default alias has different watermarks: %+v", alias)
	}
	if p := get(roomBase+"timeline", named); p.historyCursors != (historyCursors{NextCursor: foreign.Sequence, NextEditCursor: foreign.EditSequence, NextFavoriteCursor: namedStar.Sequence, NextRetractionCursor: 2}) || !slices.Equal(p.FavoriteChanges, []favoriteChange{namedStar}) {
		t.Fatalf("named snapshot: %+v", p)
	}
	if p := get(base+"favorites&limit=1", file); p.historyCursors != wantCursors || p.NextBefore != file.Sequence || !p.HasMore || !slices.Equal(p.FavoriteChanges, []favoriteChange{fileStar}) {
		t.Fatalf("favorite page should only include file: %+v", p)
	}
	if p := get(base+fmt.Sprintf("favorites&limit=1&before=%d", file.Sequence), old); p.HasMore || p.NextBefore != 0 || !slices.Equal(p.FavoriteChanges, []favoriteChange{oldStar}) {
		t.Fatalf("last favorite page: %+v", p)
	}

	// Between initial snapshot and backfill, all four independent streams move.
	newMessage := text(ctx, a.Device, "new send")
	old = edit(ctx, old, "edited old match")
	fileUnstar := star(ctx, file, false)
	recall(ctx, middle)
	older := get(base+fmt.Sprintf("timeline&limit=2&before=%d", first.NextBefore), file, old)
	if older.HasMore || older.NextBefore != 0 || !slices.Equal(older.FavoriteChanges, []favoriteChange{fileUnstar, oldStar}) || older.NextCursor != newMessage.Sequence {
		t.Fatalf("backfill should be current, live and exclusive: %+v", older)
	}
	if p := get(base+"favorites", old); p.HasMore || !slices.Equal(p.FavoriteChanges, []favoriteChange{oldStar}) {
		t.Fatalf("unstarred or recalled favorite leaked: %+v", p)
	}
	res := authenticatedRequest(t, h, "GET", "/api/v1/search?q=match", "", b.Token)
	assertStatus(t, res, 200)
	var search messagePage
	decodeResponse(t, res, &search)
	if len(search.Messages) != 2 || search.Messages[0].ID != file.ID || search.Messages[1].ID != old.ID || !slices.Equal(search.FavoriteChanges, []favoriteChange{fileUnstar, oldStar}) {
		t.Fatalf("old search hits must carry current star states: %+v", search)
	}

	// Poll from the initial marks, not from the older page's later snapshot.
	poll := fmt.Sprintf("/api/v1/messages?live_only=1&after=%d&after_edit=%d&after_retraction=%d&after_favorite=%d", first.NextCursor, first.NextEditCursor, first.NextRetractionCursor, first.NextFavoriteCursor)
	res = authenticatedRequest(t, h, "GET", poll, "", b.Token)
	assertStatus(t, res, 200)
	var delta struct {
		editPage
		Favorites []favoriteChange `json:"favorite_changes"`
	}
	decodeResponse(t, res, &delta)
	if len(delta.Messages) != 1 || delta.Messages[0].ID != newMessage.ID || len(delta.Edits) != 1 || delta.Edits[0].EditSequence != old.EditSequence ||
		!slices.Equal(delta.IDs, []string{middle.ID}) || !slices.Equal(delta.Favorites, []favoriteChange{fileUnstar}) {
		t.Fatalf("forward handoff lost or replayed events: %+v", delta)
	}
}

func TestHistoryLiveOnlyPollSkipsFailedRecallAfterSnapshot(t *testing.T) {
	h, s := newRawTestApp(t, false)
	dev := joinEditDevice(t, h, "Mac")
	room := addSyntheticRoom(t, s, "Named")
	path := "/api/v1/timelines/" + timelineID(room) + "/messages"
	create := func(ctx context.Context, text string) Message {
		t.Helper()
		m, err := s.CreateTextForDevice(ctx, dev.Device, text)
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	poll := func(after, afterRetraction int64, extra string) editPage {
		t.Helper()
		q := fmt.Sprintf("?after=%d&after_retraction=%d&limit=1%s", after, afterRetraction, extra)
		r := authenticatedRequest(t, h, "GET", path+q, "", dev.Token)
		assertStatus(t, r, 200)
		var p editPage
		decodeResponse(t, r, &p)
		return p
	}

	prior := create(room, "already recalled")
	assertStatus(t, authenticatedRequest(t, h, "DELETE", path+"/"+prior.ID, "", dev.Token), 200)
	r := authenticatedRequest(t, h, "GET", path+"?history=timeline", "", dev.Token)
	assertStatus(t, r, 200)
	var first historyPage
	decodeResponse(t, r, &first)
	if len(first.Messages) != 0 || first.NextCursor != prior.Sequence || first.NextRetractionCursor == 0 {
		t.Fatalf("wrong handoff boundary: %+v", first)
	}
	pending := create(room, "a search hit before recall")
	// A real cleanup failure leaves both the message and durable intent. No
	// completed retraction exists, so client-side tombstones cannot help.
	block := filepath.Join(s.blobsDir, pending.ID+".blob")
	if err := os.Mkdir(block, 0700); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, "DELETE", path+"/"+pending.ID, "", dev.Token), 500)
	if legacy := poll(first.NextCursor, first.NextRetractionCursor, ""); len(legacy.Messages) != 1 || legacy.Messages[0].ID != pending.ID || len(legacy.IDs) != 0 || legacy.NextRecall != first.NextRetractionCursor {
		t.Fatalf("legacy reader lost its retry control: %+v", legacy)
	}
	if live := poll(first.NextCursor, first.NextRetractionCursor, "&live_only=1"); len(live.Messages) != 0 || len(live.IDs) != 0 || live.Next != first.NextCursor || live.NextRecall != first.NextRetractionCursor {
		t.Fatalf("new reader admitted pending row or announced completion: %+v", live)
	}
	create(t.Context(), "not in this timeline")
	later := create(room, "still live")
	jump := poll(pending.Sequence-1, first.NextRetractionCursor, "&live_only=1")
	if len(jump.Messages) != 1 || jump.Messages[0].ID != later.ID || jump.Next != later.Sequence || len(jump.IDs) != 0 {
		t.Fatalf("targeted lookup should skip pending and foreign rows: %+v", jump)
	}
	if err := os.Remove(block); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, "DELETE", path+"/"+pending.ID, "", dev.Token), 200)
	if live := poll(later.Sequence, first.NextRetractionCursor, "&live_only=1"); len(live.Messages) != 0 || !slices.Equal(live.IDs, []string{pending.ID}) || live.NextRecall <= first.NextRetractionCursor {
		t.Fatalf("completion after retry missed the independent cursor: %+v", live)
	}
}

func TestHistoryConsistentDuringConcurrentWrites(t *testing.T) {
	s := openTestStore(t)
	ctx := t.Context()
	// WAL allows commits during a read transaction. A one-connection Store
	// alone would mask a split snapshot taken outside that transaction.
	writer, err := OpenStore(ctx, filepath.Dir(s.blobsDir))
	if err != nil {
		t.Fatal(err)
	}
	defer writer.Close()
	dev := syntheticDevice(t, s)
	original, err := s.CreateTextForDevice(ctx, dev, "v0")
	if err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() {
		m := original
		for i := 1; i <= 50; i++ {
			next, err := writer.EditText(ctx, dev.ID, m.ID, fmt.Sprintf("v%d", i), m.EditSequence)
			if err == nil {
				_, err = writer.setFavorite(ctx, dev.ID, m.ID, i%2 == 1)
			}
			if err != nil {
				done <- err
				return
			}
			m = next
		}
		done <- nil
	}()
	finished := false
	for {
		page, err := s.history(ctx, historyQuery{limit: 1})
		if err != nil || len(page.Messages) != 1 {
			t.Fatalf("concurrent history read: %+v %v", page, err)
		}
		m := page.Messages[0]
		if page.NextEditCursor != m.EditSequence || *m.Text != fmt.Sprintf("v%d", m.EditSequence) || page.NextCursor != m.Sequence {
			t.Fatalf("torn message/edit snapshot: %+v", page)
		}
		var star favoriteChange
		if len(page.FavoriteChanges) == 1 {
			star = page.FavoriteChanges[0]
		} else if len(page.FavoriteChanges) != 0 {
			t.Fatalf("duplicate star state: %+v", page)
		}
		if star.Sequence != page.NextFavoriteCursor || star.Favorite != (star.Sequence%2 == 1) {
			t.Fatalf("torn favorite snapshot: %+v", page)
		}
		if finished {
			if page.NextFavoriteCursor != 50 || page.NextEditCursor != 50 {
				t.Fatal("missing final commits", page)
			}
			return
		}
		select {
		case err := <-done:
			if err != nil {
				t.Fatal(err)
			}
			finished = true
		default:
		}
	}
}

func TestHistoryQueryAndPageBoundaries(t *testing.T) {
	h, s := newRawTestApp(t, false)
	a := joinEditDevice(t, h, "Laptop")
	const path = "/api/v1/messages?"
	for _, q := range []string{"history=", "history=other", "history=x&history=timeline", "history=timeline&limit=", "history=timeline&limit=0", "history=timeline&limit=101", "history=timeline&limit=2&limit=3", "history=timeline&before=", "history=timeline&before=0", "history=favorites&before=-2", "history=timeline&before=9223372036854775808", "history=timeline&before=2&before=3", "history=timeline&kind=text", "history=timeline&after=0", "history=timeline&after_retraction=0", "history=timeline&after_edit=0", "history=timeline&after_favorite=0", "history=timeline&x=%zz", "history=timeline&live_only=1", "live_only=", "live_only=0", "live_only=1&live_only=1"} {
		r := authenticatedRequest(t, h, "GET", path+q, "", a.Token)
		if r.Code != 400 || errorCode(t, r) != "invalid_request" {
			t.Errorf("%s: %d %s", q, r.Code, r.Body.String())
		}
	}
	assertStatus(t, authenticatedRequest(t, h, "GET", path+"history=timeline", "", ""), 401)
	assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/timelines/"+strings.Repeat("0", 32)+"/messages?history=timeline", "", a.Token), 404)
	var msgs []Message
	for range 51 {
		m, err := s.CreateText(t.Context(), "legacy", "note")
		if err != nil {
			t.Fatal(err)
		}
		msgs = append(msgs, m)
	}
	for _, tc := range []struct {
		query string
		count int
		next  int64
	}{
		{"history=timeline", 50, msgs[1].Sequence}, {"history=timeline&limit=100", 51, 0},
		{fmt.Sprintf("history=timeline&before=%d", msgs[50].Sequence), 50, 0},
		{"history=timeline&before=1", 0, 0}, {"history=favorites", 0, 0},
	} {
		r := authenticatedRequest(t, h, "GET", path+tc.query, "", a.Token)
		assertStatus(t, r, 200)
		var page historyPage
		decodeResponse(t, r, &page)
		if page.Messages == nil || len(page.Messages) != tc.count || page.HasMore != (tc.next != 0) || page.NextBefore != tc.next || page.NextCursor != msgs[50].Sequence || page.FavoriteChanges == nil || len(page.FavoriteChanges) != 0 {
			t.Fatalf("%s: %+v", tc.query, page)
		}
	}
}
