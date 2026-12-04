package ferry

import (
	"fmt"
	"testing"
)

func TestHistorySnapshotHandsOffAfterDeletedMaxima(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Reader")
	ctx := t.Context()
	add := func(text string) Message {
		t.Helper()
		m, e := s.CreateTextForDevice(ctx, d.Device, text)
		if e != nil {
			t.Fatal(e)
		}
		return m
	}
	old, middle, latest, gone := add("old"), add("middle"), add("latest"), add("gone")
	edited, err := s.EditText(ctx, d.Device.ID, gone.ID, "edited gone", 0)
	if err != nil {
		t.Fatal(err)
	}
	star, err := s.setFavorite(ctx, d.Device.ID, gone.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	if err = s.RetractMessage(ctx, d.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	p, err := s.history(ctx, historyQuery{limit: 2})
	if err != nil {
		t.Fatal(err)
	}
	if len(p.Messages) != 2 || p.Messages[0].ID != latest.ID || p.Messages[1].ID != middle.ID || !p.HasMore || p.NextBefore != middle.Sequence {
		t.Fatalf("page %#v", p)
	}
	if p.NextCursor != gone.Sequence || p.NextEditCursor != edited.EditSequence || p.NextFavoriteCursor != star.Sequence || p.NextRetractionCursor != 1 {
		t.Fatalf("lost deleted maxima %#v", p)
	}
	older, err := s.history(ctx, historyQuery{before: p.NextBefore, limit: 2})
	if err != nil || len(older.Messages) != 1 || older.Messages[0].ID != old.ID || older.HasMore {
		t.Fatal(older, err)
	}
	fresh := add("new after snapshot")
	changed, err := s.EditText(ctx, d.Device.ID, old.ID, "new old", 0)
	if err != nil {
		t.Fatal(err)
	}
	nextStar, err := s.setFavorite(ctx, d.Device.ID, old.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, "GET", fmt.Sprintf("/api/v1/messages?after=%d&after_edit=%d&after_favorite=%d&after_retraction=%d&live_only=1", p.NextCursor, p.NextEditCursor, p.NextFavoriteCursor, p.NextRetractionCursor), "", d.Token)
	assertStatus(t, r, 200)
	var forward struct {
		Messages []Message        `json:"messages"`
		Edits    []Message        `json:"edited_messages"`
		Stars    []favoriteChange `json:"favorite_changes"`
	}
	decodeResponse(t, r, &forward)
	if len(forward.Messages) != 1 || forward.Messages[0].ID != fresh.ID || len(forward.Edits) != 1 || forward.Edits[0].EditSequence != changed.EditSequence || len(forward.Stars) != 1 || forward.Stars[0] != nextStar {
		t.Fatalf("handoff %#v", forward)
	}
	if _, err = s.db.Exec(`INSERT INTO retractions(message_id) VALUES(?)`, old.ID); err != nil {
		t.Fatal(err)
	}
	favorites, err := s.history(ctx, historyQuery{favoritesOnly: true, limit: 10})
	if err != nil || len(favorites.Messages) != 0 {
		t.Fatal(favorites, err)
	}
	for _, q := range []string{"history=bad", "history=timeline&before=0", "history=timeline&limit=101", "history=timeline&after=0", "history=timeline&history=favorites", "live_only=0"} {
		assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/messages?"+q, "", d.Token), 400)
	}
}
