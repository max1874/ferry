package ferry

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
)

func TestYouTubeRequiresLiteralUnambiguousVideoID(t *testing.T) {
	const id = "aB_-cD12345"
	for _, raw := range []string{
		"https://youtube.com/watch?v=" + id,
		"HTTPS://M.YouTube.COM:443/watch?t=12&v=" + id + "&list=summer#tracking",
		"https://www.youtube.com/shorts/" + id + "?si=tracker",
		"https://youtu.be/" + id + "?t=2#qa",
	} {
		if u := previewURL(raw); u == nil || youtubeVideoID(u) != id {
			t.Errorf("not recognized: %s", raw)
		}
	}
	for _, raw := range []string{
		"https://www.youtube.com/", "https://youtube.com./watch?v=" + id,
		"http://youtu.be/" + id, "https://youtu.be:8443/" + id, "https://@youtu.be/" + id,
		"https://youtu.be.evil.org/" + id, "https://www.youtu.be/" + id, "https://youtube-nocookie.com/shorts/" + id,
		"https://youtu.be/" + id + "/", "https://youtu.be/" + id + "0", "https://youtu.be/../" + id, "https://youtu.be/%61B_-cD12345",
		"https://www.youtube.com/SHORTS/" + id, "https://m.youtube.com/watch/#v=" + id,
		"https://youtube.com/%77atch?v=" + id, "https://youtube.com/embed/" + id,
		"https://youtube.com/watch?V=" + id, "https://youtube.com/watch?v=%61B_-cD12345", "https://youtube.com/watch?x=v=" + id,
		"https://youtube.com/watch?v=" + id + "&v=", "https://youtube.com/watch?v&v=" + id,
		"https://youtube.com/watch?v=" + id + "&%76=another", "https://youtube.com/watch?%76=" + id,
	} {
		if u := previewURL(raw); u != nil && youtubeVideoID(u) != "" {
			t.Errorf("recognized: %s", raw)
		}
	}
}

func TestYouTubeOnlyUsesRealBoundedJSONTitle(t *testing.T) {
	const id = "jNQXAC9IVRw"
	for _, data := range []string{
		`{}`, `null`, `[]`, `{"Title":"case matters"}`, `{"title":null}`, `{"title":3}`, `{"title":[]}`,
		`{"author_name":"Not a title"}`, `{"title":"old","title":"new"}`, `{"title":"good"}[]`, `{"title":"cut"`,
		`{"title":"\ud800"}`, "{\"title\":\"\xff\"}", `{"title":"\u202e \t"}`, `{"title":" YOUTUBE  "}`, `{"title":"` + id + `"}`,
		`{"title":"Watch ` + id + ` on YouTube"}`, `{"title":"Watch ` + id + `"}`,
		`{"title":"https://youtu.be/` + id + `"}`, `{"title":"www.youtube.com/watch?v=` + id + `"}`,
		`{"title":"valid prefix","html":"` + strings.Repeat("x", previewJSONLimit) + `"}`,
	} {
		if got := youtubeTitle([]byte(data), id); got != "" {
			t.Errorf("unexpected title %q", got)
		}
	}
}

func TestLinkPreviewMixedMessageProtocol(t *testing.T) {
	const home = "https://xalalau.com/"
	const channelHome = "https://www.youtube.com/"
	const issue = "https://github.com/beacon-demo/field-notes/issues/7"
	const video = "HTTPS://M.YouTube.COM:443/watch?t=20&v=jNQXAC9IVRw&si=private#start"
	const shorts = "https://www.youtube.com/shorts/ABCDEFGHI_j?si=private"
	const share = "https://youtu.be/HarborDemo1?si=private#start"
	s, h, user := previewApp(t)
	var calls atomic.Int32
	publisher := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if r.TLS == nil || r.Method != "GET" || r.Header.Get("Accept-Encoding") != "identity" {
			t.Error("not an anonymous direct HTTPS GET")
		}
		for _, name := range []string{"Authorization", "Cookie", "Referer", "Origin", "Proxy-Authorization", "X-Ferry-Device-Kind"} {
			if r.Header.Get(name) != "" {
				t.Error("forwarded header", name)
			}
		}
		switch r.Host + r.URL.Path {
		case "www.youtube.com/oembed":
			const prefix = "format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D"
			if r.Header.Get("Accept") != "application/json" || !strings.HasPrefix(r.URL.RawQuery, prefix) {
				t.Errorf("noncanonical oEmbed request: %q", r.RequestURI)
			}
			w.Header().Set("Content-Type", "application/json; charset=UTF-8")
			switch strings.TrimPrefix(r.URL.RawQuery, prefix) {
			case "jNQXAC9IVRw":
				io.WriteString(w, `{"title":"\tA ferry\u202e at   dawn 雪 ","html":"<iframe ...>","thumbnail_url":"https://unused.com/photo", "description":"do not copy"}`)
			case "ABCDEFGHI_j":
				io.WriteString(w, `{"title":"YouTube","thumbnail_url":"https://unused.com/photo"}`)
			case "HarborDemo1":
				http.Redirect(w, r, "https://other.com/consent", http.StatusFound)
			default:
				t.Error("original query, tracking, fragment or unexpected ID sent:", r.RequestURI)
			}
		case "www.youtube.com/watch":
			if r.Header.Get("Accept") != "text/html" {
				t.Error("watch metadata is not HTML")
			}
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			switch r.RequestURI {
			case "/watch?v=jNQXAC9IVRw":
				io.WriteString(w, `<meta property="og:description" content="Field notes &amp; sketches"><meta property="og:image" content="/never-request">`)
			case "/watch?v=HarborDemo1":
				io.WriteString(w, `<meta name="description" content="From the harbor"><title>Never use a watch title</title>`)
			case "/watch?v=ABCDEFGHI_j":
				http.Redirect(w, r, "https://other.com/consent", http.StatusFound)
			default:
				t.Error("noncanonical watch request", r.RequestURI)
			}
		case "www.youtube.com/":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, `<meta property="og:title" content="YouTube"><meta name="description" content="https://youtube.com/">`)
		case "xalalau.com/":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, `<meta property="og:title" content="xalalau.com"><meta property="og:title" content="Harbor journal"><meta property="og:image" content="/photo">`)
		case "xalalau.com/photo":
			w.Header().Set("Content-Type", "image/png")
			io.WriteString(w, "invalid image")
		case "github.com/beacon-demo/field-notes/issues/7":
			w.Header().Set("Content-Type", "text/html")
			io.WriteString(w, `<title>Walking routes on the island</title>`)
		default:
			t.Error("unexpected publisher request", r.Host, r.RequestURI)
			http.NotFound(w, r)
		}
	})
	s.readPreview = controlledPreviewPublisher(t, publisher, "xalalau.com", "www.youtube.com", "github.com").read
	id := previewText(t, h, user.Token, home+"\n"+channelHome+" ("+video+"), "+share+" "+shorts+" "+issue)
	// Preferences/thumbnail are client-local: no metadata I/O from sending or
	// reading this message. A video metadata POST never requests a photo.
	assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/messages", "", user.Token), 200)
	assertStatus(t, previewPost(t, h, user.Token, id, "https://www.youtube.com/watch?v=jNQXAC9IVRw"), 404)
	assertStatus(t, previewPost(t, h, "", id, video), 401)
	if calls.Load() != 0 {
		t.Fatal("egress without an authenticated exact-token POST")
	}
	for _, tc := range []struct {
		raw, title, description string
		calls                   int32
	}{
		{video, "A ferry at dawn 雪", "Field notes & sketches", 2},
		{home, "Harbor journal", "", 2}, {channelHome, "", "", 1},
		{share, "", "From the harbor", 2}, {shorts, "", "", 2},
		{issue, "Walking routes on the island", "", 1},
	} {
		before := calls.Load()
		req := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/messages/"+id+"/link-preview", strings.NewReader(`{"url":"`+tc.raw+`"}`))
		req.Header.Set("Authorization", "Bearer "+user.Token)
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Cookie", "fixture=private")
		req.Header.Set("Origin", "http://127.0.0.1")
		req.Header.Set("Referer", "http://127.0.0.1/")
		w := httptest.NewRecorder()
		h.ServeHTTP(w, req)
		if got := calls.Load() - before; got != tc.calls || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatalf("%s: requests=%d status=%d body=%s", tc.raw, got, w.Code, w.Body.String())
		}
		if tc.title == "" && tc.description == "" {
			assertStatus(t, w, 422)
			if errorCode(t, w) != "preview_unavailable" {
				t.Fatal(w.Body.String())
			}
			continue
		}
		assertStatus(t, w, 200)
		assertJSONKeys(t, w.Body.Bytes(), "link preview", []string{"title", "description", "image"})
		var card linkPreview
		decodeResponse(t, w, &card)
		if card.Title != tc.title || card.Description != tc.description || card.Image != nil {
			t.Fatalf("%s: %+v", tc.raw, card)
		}
	}
}

func TestYouTubeRejectsMixedDNSBeforeDial(t *testing.T) {
	s, h, user := previewApp(t)
	web := previewWeb{
		lookup: func(ctx context.Context, network, host string) ([]netip.Addr, error) {
			if host != "www.youtube.com." || network != "ip" {
				t.Fatal(host, network)
			}
			return []netip.Addr{netip.MustParseAddr("8.8.8.8"), netip.MustParseAddr("10.1.2.3")}, nil
		},
		interfaces: func() ([]net.Addr, error) {
			return []net.Addr{&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)}}, nil
		},
		dial: func(context.Context, string, string) (net.Conn, error) {
			t.Fatal("dial after mixed DNS")
			return nil, nil
		},
	}
	s.readPreview = web.read
	const raw = "https://youtu.be/jNQXAC9IVRw"
	id := previewText(t, h, user.Token, raw)
	assertStatus(t, previewPost(t, h, user.Token, id, raw), 422)
}
