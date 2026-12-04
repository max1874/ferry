package ferry

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
)

func TestPreviewURLPolicy(t *testing.T) {
	for _, raw := range []string{"http://localhost/", "http://printer/", "http://box.local/", "http://box.home.arpa/", "http://a.internal/", "http://a.test/", "http://127.1/", "http://2130706433/", "http://10.0.0.1/", "http://[fe80::1%25eth0]/", "http://[::ffff:127.0.0.1]/", "file://news.publicsite.com/a", "http://user:pass@publicsite.com/", "https://@publicsite.com/", "https://publicsite.com:80/a", "https://publicsite.com:/a", "https://publicsite.com/a\\b", "https://publicsite.com/%5c", "https://publicsite.com/a%0D", "https://publicsite.com/a\tb", "https://publicsite.com/a\u202eb"} {
		if u := previewURL(raw); u != nil {
			t.Errorf("accepted %q", raw)
		}
	}
	for _, raw := range []string{"HTTPS://PublicSite.com:443", "http://publicsite.com:80/", "https://8.8.8.8/page", "https://[2606:4700:4700::1111]/a"} {
		if u := previewURL(raw); u == nil {
			t.Errorf("rejected %q", raw)
		}
	}
	page := previewURL("https://publicsite.com/news/a")
	for _, ref := range []string{"//elsewhere.com/", "http://publicsite.com/image", "//publicsite.com:1234/x", "//user@publicsite.com/img", "data:image/png,abc", "#self", `img\bad`, "/bad%0a"} {
		if u := previewImageURL(page, ref); u != nil {
			t.Errorf("accepted image ref %q", ref)
		}
	}
	if u := previewImageURL(page, "../picture%20one.png"); u == nil || u.String() != "https://publicsite.com/picture%20one.png" {
		t.Fatalf("relative image = %v", u)
	}
}

// No OS resolution or Internet socket in the fixture. Even the allowed IP is
// only an expected dial argument; the other end of the pipe is a fake origin.
func previewPipe(t *testing.T, answers func() []netip.Addr, respond func(*http.Request) string) previewWeb {
	t.Helper()
	return previewWeb{
		lookup: func(ctx context.Context, network, host string) ([]netip.Addr, error) {
			if _, ok := ctx.Deadline(); !ok || host != "news.publicsite.com." || network != "ip" {
				t.Errorf("resolver contract: %s %s", network, host)
			}
			return answers(), nil
		},
		interfaces: func() ([]net.Addr, error) {
			return []net.Addr{&net.IPNet{IP: net.IPv4(9, 9, 9, 9), Mask: net.CIDRMask(24, 32)}}, nil
		},
		dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			deadline, ok := ctx.Deadline()
			if !ok || network != "tcp" || address != "8.8.8.8:80" {
				t.Errorf("not pinned: %s %s", network, address)
				return nil, errors.New("bad dial")
			}
			a, b := net.Pipe()
			_ = b.SetDeadline(deadline)
			go func() {
				defer b.Close()
				r, err := http.ReadRequest(bufio.NewReader(b))
				if err != nil {
					t.Error(err)
					return
				}
				defer r.Body.Close()
				_, _ = io.WriteString(b, respond(r))
			}()
			return a, nil
		},
	}
}

func TestPreviewDestinationRejectsEverySpecialOrLocalAnswer(t *testing.T) {
	for _, ip := range strings.Fields(`0.0.0.1 10.0.0.1 100.64.0.1 127.0.0.1 169.254.169.254 172.16.0.1 192.0.0.9 192.0.2.1 192.31.196.1 192.52.193.1 192.88.99.1 192.168.0.1 192.175.48.1 198.19.0.1 198.51.100.1 203.0.113.1 224.0.0.1 240.0.0.1 :: ::1 fc00::1 fe80::1 fec0::1 ff02::1 64:ff9b::1 100::1 2001::1 2001:2::1 2001:db8::1 2002::1 2620:4f:8000::1 3fff::1 ::ffff:10.0.0.1 9.9.9.9 9.9.9.42`) {
		t.Run(ip, func(t *testing.T) {
			web := previewPipe(t, func() []netip.Addr { return []netip.Addr{netip.MustParseAddr("8.8.8.8"), netip.MustParseAddr(ip)} }, nil)
			web.dial = func(context.Context, string, string) (net.Conn, error) {
				t.Error("dial with mixed answer set")
				return nil, errors.New("denied")
			}
			if data, _ := web.read(t.Context(), previewURL("http://news.publicsite.com/"), previewHTML); data != nil {
				t.Fatal("returned data")
			}
		})
	}
	web := previewPipe(t, nil, nil)
	web.interfaces = func() ([]net.Addr, error) { return nil, errors.New("OS unavailable") }
	if _, ok := web.destination(t.Context(), "8.8.8.8"); ok {
		t.Error("allowed address with unknown interfaces")
	}
}

func previewHTTP(status int, headers, body string) string {
	return fmt.Sprintf("HTTP/1.1 %d response\r\n%sConnection: close\r\n\r\n%s", status, headers, body)
}

func TestLinkPreviewPinnedUncredentialedFetchAndImageRevalidation(t *testing.T) {
	const raw = "http://news.publicsite.com/report?edition=2#top"
	s, h, user := previewApp(t)
	id := previewText(t, h, user.Token, raw)
	n := 0
	web := previewPipe(t, func() []netip.Addr {
		n++
		if n == 2 {
			return []netip.Addr{netip.MustParseAddr("192.168.1.2")}
		}
		return []netip.Addr{netip.MustParseAddr("::ffff:8.8.8.8"), netip.MustParseAddr("1.1.1.1")}
	}, func(r *http.Request) string {
		if r.Method != "GET" || r.Host != "news.publicsite.com" || r.RequestURI != "/report?edition=2" || r.Header.Get("Accept-Encoding") != "identity" {
			t.Errorf("unexpected request %s %s %s", r.Method, r.Host, r.RequestURI)
		}
		for _, k := range []string{"Authorization", "Cookie", "Referer", "Origin", "X-Ferry-Device-Kind", "Proxy-Authorization", "X-Forwarded-For"} {
			if r.Header.Get(k) != "" {
				t.Error("forwarded", k)
			}
		}
		return previewHTTP(200, "Content-Type: text/html; charset=UTF-8\r\nSet-Cookie: session=remote\r\n", `<title>Public report</title><meta property=og:image content=/photo>`)
	})
	t.Setenv("HTTP_PROXY", "http://proxy.invalid:8080")
	t.Setenv("NO_PROXY", "")
	s.readPreview = web.read
	req := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/messages/"+id+"/link-preview", strings.NewReader(`{"url":"`+raw+`"}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Authorization", "Bearer "+user.Token)
	req.Header.Set("Cookie", "ferry=cookie")
	req.Header.Set("X-Ferry-Device-Kind", "browser")
	req.Header.Set("Origin", "http://127.0.0.1")
	req.Header.Set("Referer", "http://127.0.0.1/")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)
	assertStatus(t, w, 200)
	assertBodyContains(t, w, `"title":"Public report","description":"","image":null`)
	if n != 2 || len(w.Result().Cookies()) != 0 {
		t.Fatal(n, w.Header())
	}
}

func TestPreviewHTTPReadBoundsAndFailures(t *testing.T) {
	const raw = "http://news.publicsite.com/"
	for _, tc := range []struct {
		name, response string
		kind           previewKind
		size           int
	}{
		{"page prefix", previewHTTP(200, "Content-Type: text/html\r\n", strings.Repeat("x", previewByteLimit+1024)), previewHTML, previewByteLimit},
		{"unknown-length image too large", previewHTTP(200, "Content-Type: image/jpeg\r\n", strings.Repeat("a", previewByteLimit+1)), previewPhoto, 0},
		{"exactly at limit", previewHTTP(200, "Content-Type: image/png\r\n", strings.Repeat("a", previewByteLimit)), previewPhoto, previewByteLimit},
		{"redirect", previewHTTP(302, "Location: /new\r\nContent-Type: text/html\r\n", "<title>not a preview</title>"), previewHTML, 0},
		{"upstream error", previewHTTP(404, "Content-Type: text/html\r\n", "<title>server error detail</title>"), previewHTML, 0},
		{"wrong type", previewHTTP(200, "Content-Type: application/octet-stream\r\n", "<title>x</title>"), previewHTML, 0},
		{"unsupported coding", previewHTTP(200, "Content-Encoding: br\r\nContent-Type: text/html\r\n", "fake"), previewHTML, 0},
		{"unsupported image type", previewHTTP(200, "Content-Type: image/svg+xml\r\n", "image"), previewPhoto, 0},
		{"excess headers", previewHTTP(200, "Content-Type: text/html\r\nX-Data: "+strings.Repeat("a", 40<<10)+"\r\n", "<title>x</title>"), previewHTML, 0},
		{"complete JSON", previewHTTP(200, "Content-Type: application/json; charset=UTF-8\r\n", strings.Repeat("x", previewJSONLimit)), previewJSON, previewJSONLimit},
		{"oversize JSON, unknown length", previewHTTP(200, "Content-Type: application/json\r\n", strings.Repeat("x", previewJSONLimit+1)), previewJSON, 0},
		{"HTML not oEmbed", previewHTTP(200, "Content-Type: text/html\r\n", `{"title":"wrong MIME"}`), previewJSON, 0},
		{"oEmbed charset", previewHTTP(200, "Content-Type: application/json; charset=utf-16\r\n", "{}"), previewJSON, 0},
		{"oEmbed encoding", previewHTTP(200, "Content-Type: application/json\r\nContent-Encoding: gzip\r\n", "{}"), previewJSON, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			n := 0
			web := previewPipe(t, func() []netip.Addr { n++; return []netip.Addr{netip.MustParseAddr("8.8.8.8")} }, func(r *http.Request) string { return tc.response })
			data, _ := web.read(t.Context(), previewURL(raw), tc.kind)
			if len(data) != tc.size || n != 1 {
				t.Fatalf("read %d bytes, %d resolutions", len(data), n)
			}
		})
	}
}

func TestLinkPreviewUpstreamErrorsAreOpaque(t *testing.T) {
	s, h, user := previewApp(t)
	const raw = "http://news.publicsite.com/"
	id := previewText(t, h, user.Token, raw)
	web := previewPipe(t, func() []netip.Addr { return []netip.Addr{netip.MustParseAddr("8.8.8.8")} }, func(*http.Request) string {
		return previewHTTP(500, "Content-Type: text/html\r\n", "PRIVATE DETAIL 10.0.0.5")
	})
	for range 2 {
		s.readPreview = web.read
		w := previewPost(t, h, user.Token, id, raw)
		assertStatus(t, w, 422)
		if errorCode(t, w) != "preview_unavailable" || strings.Contains(w.Body.String(), "PRIVATE") || strings.Contains(w.Body.String(), "10.0.0.5") || strings.Contains(w.Body.String(), raw) {
			t.Fatal(w.Body.String())
		}
		web.lookup = func(context.Context, string, string) ([]netip.Addr, error) {
			return nil, errors.New("PRIVATE DNS failure at 10.0.0.5")
		}
	}
}
