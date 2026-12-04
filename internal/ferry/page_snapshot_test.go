package ferry

import (
	"fmt"
	"testing"
)

func TestFavoritesSnapshotContainsAllWatermarksAndHandsOff(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Favorites reader")
	ctx := t.Context()
	add := func(text string) Message {
		t.Helper()
		m, err := s.CreateTextForDevice(ctx, d.Device, text)
		if err != nil {
			t.Fatal(err)
		}
		return m
	}
	older, retained, gone := add("older"), add("retained"), add("gone")
	for _, m := range []Message{older, retained} {
		if _, err := s.setFavorite(ctx, d.Device.ID, m.ID, true); err != nil {
			t.Fatal(err)
		}
	}
	edit, err := s.EditText(ctx, d.Device.ID, gone.ID, "edited before recall", 0)
	if err != nil {
		t.Fatal(err)
	}
	star, err := s.setFavorite(ctx, d.Device.ID, gone.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	if err := s.RetractMessage(ctx, d.Device.ID, gone.ID); err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, "GET", "/api/v1/favorites?limit=1", "", d.Token)
	assertStatus(t, r, 200)
	assertJSONKeys(t, r.Body.Bytes(), "favorite snapshot", []string{"messages", "favorite_changes", "has_more", "next_before", "next_cursor", "next_retraction_cursor", "next_edit_cursor", "next_favorite_cursor", "next_tag_cursor", "tags_revision"})
	var p snapshotMessagePage
	decodeResponse(t, r, &p)
	if len(p.Messages) != 1 || p.Messages[0].ID != retained.ID || !p.HasMore || p.NextBefore != retained.Sequence ||
		p.NextCursor != gone.Sequence || p.NextEditCursor != edit.EditSequence || p.NextFavoriteCursor != star.Sequence || p.NextRetractionCursor != 1 {
		t.Fatalf("incomplete favorite snapshot: %+v", p)
	}
	r = authenticatedRequest(t, h, "GET", fmt.Sprintf("/api/v1/favorites?limit=1&before=%d", p.NextBefore), "", d.Token)
	assertStatus(t, r, 200)
	var olderPage snapshotMessagePage
	decodeResponse(t, r, &olderPage)
	if len(olderPage.Messages) != 1 || olderPage.Messages[0].ID != older.ID || olderPage.HasMore {
		t.Fatalf("older page %+v", olderPage)
	}
	next, err := s.setFavorite(ctx, d.Device.ID, retained.ID, false)
	if err != nil {
		t.Fatal(err)
	}
	r = authenticatedRequest(t, h, "GET", fmt.Sprintf("/api/v1/messages?after=%d&after_edit=%d&after_retraction=%d&after_favorite=%d", p.NextCursor, p.NextEditCursor, p.NextRetractionCursor, p.NextFavoriteCursor), "", d.Token)
	assertStatus(t, r, 200)
	var changes struct {
		Stars []favoriteChange `json:"favorite_changes"`
	}
	decodeResponse(t, r, &changes)
	if len(changes.Stars) != 1 || changes.Stars[0] != next {
		t.Fatalf("favorite handoff lost change: %+v", changes)
	}
}
