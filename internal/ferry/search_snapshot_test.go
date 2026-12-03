package ferry

import "testing"

func TestSearchSnapshotIncludesCurrentFavoriteWatermark(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Reader")
	m, err := s.CreateTextForDevice(t.Context(), d.Device, "Needle")
	if err != nil {
		t.Fatal(err)
	}
	star, err := s.setFavorite(t.Context(), d.Device.ID, m.ID, true)
	if err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, "GET", "/api/v1/search?q=needle", "", d.Token)
	assertStatus(t, r, 200)
	var p snapshotMessagePage
	decodeResponse(t, r, &p)
	if len(p.Messages) != 1 || p.Messages[0].ID != m.ID || p.NextCursor != m.Sequence || p.NextFavoriteCursor != star.Sequence ||
		len(p.FavoriteChanges) != 1 || p.FavoriteChanges[0] != star {
		t.Fatalf("search snapshot %+v", p)
	}
}
