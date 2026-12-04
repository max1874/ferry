package ferry

import (
	"strings"
	"testing"
)

func TestContentTypeFilterWithAndWithoutText(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Filter")
	cases := []struct{ name, mime, kind string }{
		{"photo.HEIC", "application/octet-stream", "media"}, {"clip.MP4", "application/octet-stream", "media"},
		{"loop.gif", "image/gif", "gif"}, {"Voice-2026-12-03T12-00-00-123Z.weba", "audio/webm", "voice"},
		{"voice-note.weba", "audio/webm", "music"}, {"track.flac", "audio/flac", "music"}, {"readme.txt", "text/plain", "document"},
	}
	for _, c := range cases {
		m, err := s.CreateFileForDevice(t.Context(), d.Device, c.name, c.mime, strings.NewReader("bytes"))
		if err != nil {
			t.Fatal(err)
		}
		page, err := s.search(t.Context(), searchQuery{text: c.name, kinds: []string{c.kind}, limit: 10})
		if err != nil || len(page.Messages) != 1 || page.Messages[0].ID != m.ID {
			t.Fatalf("%s %#v %v", c.name, page, err)
		}
	}
	link, err := s.CreateTextForDevice(t.Context(), d.Device, "open https://example.org/path.")
	if err != nil {
		t.Fatal(err)
	}
	if _, err = s.CreateTextForDevice(t.Context(), d.Device, "not http:// or plain example.org"); err != nil {
		t.Fatal(err)
	}
	r := authenticatedRequest(t, h, "GET", "/api/v1/search?kind=link", "", d.Token)
	assertStatus(t, r, 200)
	var p messagePage
	decodeResponse(t, r, &p)
	if len(p.Messages) != 1 || p.Messages[0].ID != link.ID {
		t.Fatal(p)
	}
	for _, q := range []string{"kind=invalid", "kind=media&kind=music", "kind=all", "kind="} {
		assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/search?"+q, "", d.Token), 400)
	}
}
