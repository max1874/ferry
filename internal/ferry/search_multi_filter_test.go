package ferry

import (
	"fmt"
	"slices"
	"strings"
	"testing"
)

func TestSearchSeveralKindsAndTags(t *testing.T) {
	a := newLifecycleApp(t)
	named := catalogCreate(t, a.h, a.dev.Token, "Elsewhere")
	x := a.createTag(`{"name":"X","color":"blue","scope":"all"}`)
	y := a.createTag(`{"name":"Y","color":"green","scope":"all"}`)
	away := a.createTag(localTagBody("Away", "red", named.ID))
	upload := func(name string) (m Message) {
		decodeResponse(t, a.upload(a.dev.Token, "/api/v1", name, "png bytes"), &m)
		return m
	}
	t1 := a.send("/api/v1", `{"text":"plain tagged"}`)
	l1 := a.send("/api/v1", `{"text":"see https://example.com/one"}`)
	img := upload("photo.png")
	l2 := a.send("/api/v1", `{"text":"see https://example.com/two"}`)
	img2 := upload("other.png")
	a.tag("/api/v1", []string{t1.ID, img.ID}, []string{x.ID}, nil)
	a.tag("/api/v1", []string{l1.ID}, []string{y.ID}, nil)
	search := func(path string, want ...Message) messagePage {
		t.Helper()
		var page messagePage
		decodeResponse(t, a.call("GET", path, "", 200), &page)
		var got, expected []string
		for _, m := range page.Messages {
			got = append(got, m.ID)
		}
		for _, m := range want {
			expected = append(expected, m.ID)
		}
		if !slices.Equal(got, expected) {
			t.Fatalf("%s = %v, want %v", path, got, expected)
		}
		return page
	}
	const base = "/api/v1/search?"
	// A single value is unchanged.
	search(base+"kind=media", img2, img)
	search(base+"tag="+x.ID, img, t1)
	search(base+"kind=all&tag="+y.ID, l1)
	// OR within kinds, OR within tags, AND across.
	search(base+"kind=media&kind=link", img2, l2, img, l1)
	search(base+"tag="+x.ID+"&tag="+y.ID, img, l1, t1)
	search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID, img, l1)
	search(base + "kind=link&tag=" + x.ID)
	search(base+"q=one&kind=media&kind=link&tag="+x.ID+"&tag="+y.ID, l1)
	// Paging keeps the whole query.
	first := search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID+"&limit=1", img)
	if first.NextBefore != img.Sequence {
		t.Fatalf("next_before = %d, want %d", first.NextBefore, img.Sequence)
	}
	search(base+"kind=media&kind=link&tag="+x.ID+"&tag="+y.ID+"&limit=1&before="+fmt.Sprint(first.NextBefore), l1)
	// A tag that exists but is not available here matches nothing; an unknown one (deleted since
	// the client read the catalog) drops out, and only a filter with no known tag left is 404.
	search(base + "tag=" + away.ID)
	search(base+"tag="+x.ID+"&tag="+away.ID, img, t1)
	search(base+"tag="+x.ID+"&tag="+strings.Repeat("a", 32), img, t1)
	a.callCode("GET", base+"tag="+strings.Repeat("a", 32), "", 404, "not_found")
	// Limits and malformed repeats.
	many := make([]string, maxTags+1)
	for i := range many {
		many[i] = "tag=" + fmt.Sprintf("%032x", i+1)
	}
	for _, q := range []string{"kind=media&kind=media", "kind=all&kind=media", "kind=media&kind=", "kind=media&kind=any",
		"tag=" + x.ID + "&tag=", "tag=" + x.ID + "&tag=abc", strings.Join(many, "&"), "q=a&q=b", "limit=1&limit=2&kind=media"} {
		a.callCode("GET", base+q, "", 400, "invalid_request")
	}
	a.callCode("GET", base+strings.Join(many[:maxTags], "&"), "", 404, "not_found")
}
