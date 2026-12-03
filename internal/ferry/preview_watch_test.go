package ferry

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestWatchDescriptionReadsOnlyPublishedUsefulHeadMetadata(t *testing.T) {
	const id, title = "HarborDemo1", "West harbor"
	for _, tc := range []struct{ head, want string }{
		{`<meta name='description' content='Fallback'><META property="og:description" content="  Fishing&#10; &amp; sailing 舟  ">`, "Fishing & sailing 舟"},
		{`<meta property=og:description content='West harbor'><meta name=description content='South dock'>`, "South dock"},
		{`<meta name=description content='YouTube&#10;West harbor&#13;https://youtu.be/HarborDemo1&#10;youtu.be/a https://youtube.com/b&#10;With maps from chart.org'>`, "With maps from chart.org"},
		{`<meta name=description content='Watch West harbor on YouTube.'>`, ""},
		{`<meta name=description content='Enjoy the videos and music you love, upload original content, and share it all with friends, family, and the world on YouTube.'>`, ""},
		{`<meta name=description content='Share your videos with friends, family, and the world'>`, ""},
		{`<meta name=description content='Share your videos with friends, family and the world on YouTube.'>`, ""},
		{`<meta name=description content='WEST&#10;HARBOR'>`, ""},
		{`<meta name=description content='www.youtube.com/watch?v=HarborDemo1'>`, ""},
		{`<meta name=description content='HarborDemo1'>`, ""},
		{`<meta name=description content='` + strings.Repeat("舟", 402) + `'>`, strings.Repeat("舟", 400)},
		{`<title>Never a description</title><meta name=twitter:description content=ignored><meta itemprop=description content=ignored>`, ""},
		{`<!-- <meta name=description content=ignored> --><script>"<meta name=description content=ignored>"</script><body><meta name=description content=ignored>`, ""},
		{`<meta name=description content='incomplete`, ""},
		{"<meta name=description content='invalid \xff'>", ""},
	} {
		if got := youtubeDescription([]byte(tc.head), title, id); got != tc.want {
			t.Errorf("head %.80q: got %q; want %q", tc.head, got, tc.want)
		}
	}
}

// Each POST uses the same live token. Only the synthetic TLS publisher's
// response changes: no stale description can survive a failure/rollback.
func TestWatchDescriptionPartialResults(t *testing.T) {
	const id = "HarborDemo1"
	const watchURI = "/watch?v=" + id
	const oembedURI = "/oembed?format=json&url=https%3A%2F%2Fwww.youtube.com%2Fwatch%3Fv%3D" + id
	const raw = "https://youtu.be/" + id + "?si=private#fragment"
	s, h, user := previewApp(t)
	message := previewText(t, h, user.Token, raw)
	title := strings.Repeat("舟", 205)
	cases := []struct{ mode, head, description string }{
		{"head then hanging body", `<head><meta name=description content='At sea'></head>`, "At sea"},
		{"hanging head", `<head>`, ""},
		{"malformed head", `<meta property=og:description content="incomplete`, ""},
		{"no description", `<meta property=og:title content="not a description"><body>video text`, ""},
		{"identical untruncated title", fmt.Sprintf(`<meta name=description content=%q>`, title), ""},
		{"identical display title", fmt.Sprintf(`<meta property=og:description content=%q><meta name=description content="Actual description">`, strings.Repeat("舟", 200)), "Actual description"},
		{"beyond prefix", strings.Repeat(" ", previewByteLimit) + `<meta name=description content=outside>`, ""},
		{"redirect", "", ""},
		{"bad MIME", `<meta name=description content=wrong>`, ""},
		{"offline watch", "", ""},
		{"watch DNS changed", "", ""},
	}
	var which, requests, dials, resolutions atomic.Int32
	pub := controlledPreviewPublisher(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Method != http.MethodGet || r.TLS == nil || r.Host != "www.youtube.com" {
			t.Error("not a canonical HTTPS GET")
		}
		switch r.RequestURI {
		case oembedURI:
			w.Header().Set("Content-Type", "application/json")
			fmt.Fprintf(w, `{"title":%q,"description":"not published here"}`, title)
		case watchURI:
			tc := cases[which.Load()]
			w.Header().Set("Content-Type", "text/html")
			switch tc.mode {
			case "redirect":
				http.Redirect(w, r, "/user/someone", http.StatusFound)
				return
			case "bad MIME":
				w.Header().Set("Content-Type", "application/json")
			}
			io.WriteString(w, tc.head)
			if tc.mode == "head then hanging body" || tc.mode == "hanging head" {
				w.(http.Flusher).Flush()
				<-r.Context().Done()
			}
		default:
			t.Error("unexpected publisher destination", r.URL)
		}
	}), "www.youtube.com")
	resolve := pub.lookup
	pub.lookup = func(ctx context.Context, network, host string) ([]netip.Addr, error) {
		n := resolutions.Add(1)
		ips, err := resolve(ctx, network, host)
		if cases[which.Load()].mode == "watch DNS changed" && n == 2 {
			ips = append(ips, netip.MustParseAddr("10.2.3.4"))
		}
		return ips, err
	}
	pinned := pub.dial
	pub.dial = func(ctx context.Context, network, addr string) (net.Conn, error) {
		n := dials.Add(1)
		if cases[which.Load()].mode == "offline watch" && n == 2 {
			if addr != "93.184.216.34:443" || network != "tcp" {
				t.Errorf("unexpected dial %s %s", network, addr)
			}
			return nil, errors.New("publisher offline")
		}
		return pinned(ctx, network, addr)
	}
	s.readPreview = pub.read
	for i, tc := range cases {
		t.Run(tc.mode, func(t *testing.T) {
			which.Store(int32(i))
			resolutions.Store(0)
			dials.Store(0)
			requests.Store(0)
			// An abbreviated caller deadline is still shared: the optional
			// read must leave budget for the independent final live check.
			ctx, cancel := context.WithTimeout(t.Context(), 1500*time.Millisecond)
			defer cancel()
			req := httptest.NewRequestWithContext(ctx, "POST", "http://127.0.0.1/api/v1/messages/"+message+"/link-preview", strings.NewReader(`{"url":"`+raw+`"}`))
			req.Header.Set("Authorization", "Bearer "+user.Token)
			req.Header.Set("Content-Type", "application/json")
			w := httptest.NewRecorder()
			h.ServeHTTP(w, req)
			assertStatus(t, w, 200)
			var card linkPreview
			decodeResponse(t, w, &card)
			wantDials, wantRequests := int32(2), int32(2)
			switch tc.mode {
			case "offline watch":
				wantRequests = 1
			case "watch DNS changed":
				wantDials, wantRequests = 1, 1
			}
			if resolutions.Load() != 2 || dials.Load() != wantDials || requests.Load() != wantRequests || card.Title != strings.Repeat("舟", 200) || card.Description != tc.description || card.Image != nil {
				t.Fatalf("dials=%d requests=%d card=%+v", dials.Load(), requests.Load(), card)
			}
		})
	}
}
