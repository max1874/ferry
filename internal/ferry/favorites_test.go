package ferry

import (
	"fmt"
	"net/http"
	"testing"
)

func TestFavoritesSynchronizeAndRemainIdempotent(t *testing.T) {
	h, store := newRawTestApp(t, false)
	one, two := joinTestDevice(t, h, "One"), joinTestDevice(t, h, "Two")
	m, err := store.CreateTextForDevice(t.Context(), one.Device, "keep this")
	if err != nil {
		t.Fatal(err)
	}
	set := func(token string, value bool) favoriteChange {
		t.Helper()
		r := authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+m.ID+"/favorite", fmt.Sprintf(`{"favorite":%t}`, value), token)
		assertStatus(t, r, 200)
		var c favoriteChange
		decodeResponse(t, r, &c)
		return c
	}
	zero := set(one.Token, false)
	if zero.Sequence != 0 || zero.Favorite {
		t.Fatal(zero)
	}
	star := set(one.Token, true)
	if !star.Favorite || star.Sequence <= 0 || set(two.Token, true) != star {
		t.Fatal("star replay allocated a new version")
	}
	r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?after_favorite=0&after_edit=0", "", two.Token)
	assertStatus(t, r, 200)
	var page struct {
		Changes []favoriteChange `json:"favorite_changes"`
		Next    int64            `json:"next_favorite_cursor"`
	}
	decodeResponse(t, r, &page)
	if len(page.Changes) != 1 || page.Changes[0] != star || page.Next != star.Sequence {
		t.Fatalf("sync %#v", page)
	}
	r = authenticatedRequest(t, h, http.MethodGet, "/api/v1/favorites", "", two.Token)
	var favorites messagePage
	decodeResponse(t, r, &favorites)
	if len(favorites.Messages) != 1 || favorites.Messages[0].ID != m.ID {
		t.Fatalf("favorites %#v", favorites)
	}
	unstar := set(two.Token, false)
	if unstar.Favorite || unstar.Sequence <= star.Sequence || set(one.Token, false) != unstar {
		t.Fatal("unstar replay changed state")
	}
	set(one.Token, true)
	assertStatus(t, authenticatedRequest(t, h, http.MethodDelete, "/api/v1/messages/"+m.ID, "", one.Token), 200)
	assertStatus(t, authenticatedRequest(t, h, http.MethodPut, "/api/v1/messages/"+m.ID+"/favorite", `{"favorite":true}`, one.Token), 404)
	r = authenticatedRequest(t, h, http.MethodGet, "/api/v1/favorites", "", two.Token)
	decodeResponse(t, r, &favorites)
	if len(favorites.Messages) != 0 {
		t.Fatal("deleted favorite survived")
	}
}

func TestFavoriteValidationAndSparsePages(t *testing.T) {
	h, store := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Reader")
	var starred []Message
	for i := 0; i < 6; i++ {
		m, err := store.CreateTextForDevice(t.Context(), d.Device, fmt.Sprint(i))
		if err != nil {
			t.Fatal(err)
		}
		if i%2 == 0 {
			starred = append(starred, m)
			if _, err = store.setFavorite(t.Context(), d.Device.ID, m.ID, true); err != nil {
				t.Fatal(err)
			}
		}
	}
	endpoint := "/api/v1/messages/" + starred[0].ID + "/favorite"
	for _, body := range []string{`{}`, `{"favorite":null}`, `{"favorite":1}`, `{"favorite":true,"extra":1}`, `{"favorite":true,"favorite":false}`} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodPut, endpoint, body, d.Token), 400)
	}
	for _, q := range []string{"after_favorite=-1", "after_favorite=", "after_favorite=0&after_favorite=1"} {
		assertStatus(t, authenticatedRequest(t, h, http.MethodGet, "/api/v1/messages?"+q, "", d.Token), 400)
	}
	first, err := readMessagePage(t.Context(), store.db, 0, 2, true, "")
	if err != nil {
		t.Fatal(err)
	}
	if !first.HasMore || len(first.Messages) != 2 || first.NextBefore != starred[1].Sequence {
		t.Fatalf("first %#v", first)
	}
	last, err := readMessagePage(t.Context(), store.db, first.NextBefore, 2, true, "")
	if err != nil {
		t.Fatal(err)
	}
	if last.HasMore || len(last.Messages) != 1 || last.Messages[0].ID != starred[0].ID {
		t.Fatalf("last %#v", last)
	}
}
