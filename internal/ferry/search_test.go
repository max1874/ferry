package ferry

import (
	"fmt"
	"net/http"
	"net/url"
	"strings"
	"testing"
)

func TestSearchWholeHistoryCurrentEditsAndLiteralUnicode(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Searcher")
	first, err := s.CreateTextForDevice(t.Context(), d.Device, "old literal 100% Σ")
	if err != nil {
		t.Fatal(err)
	}
	for i := 0; i < 205; i++ {
		if _, err = s.CreateTextForDevice(t.Context(), d.Device, fmt.Sprintf("filler %d", i)); err != nil {
			t.Fatal(err)
		}
	}
	last, err := s.CreateFileForDevice(t.Context(), d.Device, "100% ς.txt", "text/plain", strings.NewReader("do not index body"))
	if err != nil {
		t.Fatal(err)
	}
	get := func(q string) messagePage {
		t.Helper()
		r := authenticatedRequest(t, h, http.MethodGet, "/api/v1/search?"+q, "", d.Token)
		assertStatus(t, r, 200)
		var p messagePage
		decodeResponse(t, r, &p)
		return p
	}
	page := get("q=" + url.QueryEscape("100% σ") + "&limit=1")
	if len(page.Messages) != 1 || page.Messages[0].ID != last.ID || !page.HasMore {
		t.Fatal(page)
	}
	page = get(fmt.Sprintf("q=%s&limit=1&before=%d", url.QueryEscape("100% σ"), page.NextBefore))
	if len(page.Messages) != 1 || page.Messages[0].ID != first.ID || page.HasMore {
		t.Fatal(page)
	}
	if p := get("q=do%20not%20index%20body"); len(p.Messages) != 0 {
		t.Fatal("indexed attachment bytes")
	}
	if _, err = s.EditText(t.Context(), d.Device.ID, first.ID, "replacement", 0); err != nil {
		t.Fatal(err)
	}
	if p := get("q=old%20literal"); len(p.Messages) != 0 {
		t.Fatal("stale text remained searchable")
	}
	if _, err = s.db.Exec(`INSERT INTO retractions(message_id) VALUES(?)`, last.ID); err != nil {
		t.Fatal(err)
	}
	if p := get("q=100%25"); len(p.Messages) != 0 {
		t.Fatal("pending deletion leaked into search")
	}
	for _, q := range []string{"q=", "q=x&limit=0", "q=x&q=y", "q=x&before=-1", "q=" + strings.Repeat("x", 257)} {
		assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/search?"+q, "", d.Token), 400)
	}
}
