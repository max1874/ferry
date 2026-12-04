package ferry

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/png"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func previewApp(t *testing.T) (*server, http.Handler, claimResponse) {
	t.Helper()
	s := &server{store: openTestStore(t), logger: log.New(io.Discard, "", 0), now: time.Now}
	h := s.routes(boundaryPolicy{})
	user := previewJoin(t, h)
	assertStatus(t, authenticatedRequest(t, h, "PUT", "/api/v1/settings/link-previews", `{"enabled":true}`, user.Token), 200)
	return s, h, user
}

func previewJoin(t *testing.T, h http.Handler) claimResponse {
	t.Helper()
	w := requestJSON(t, h, "POST", "/api/v1/access/join", `{"device_name":"Browser","password":""}`)
	assertStatus(t, w, 201)
	return decodeClaim(t, w)
}

func previewText(t *testing.T, h http.Handler, token, text string) string {
	t.Helper()
	b, _ := json.Marshal(map[string]string{"text": text})
	w := authenticatedRequest(t, h, "POST", "/api/v1/messages/text", string(b), token)
	assertStatus(t, w, 201)
	var m Message
	decodeResponse(t, w, &m)
	return m.ID
}

func previewPost(t *testing.T, h http.Handler, token, id, raw string) *httptest.ResponseRecorder {
	t.Helper()
	b, _ := json.Marshal(map[string]string{"url": raw})
	return authenticatedRequest(t, h, "POST", "/api/v1/messages/"+id+"/link-preview", string(b), token)
}

func TestLinkPreviewHomepage(t *testing.T) {
	for _, home := range []string{"https://xalalau.com/", "https://www.youtube.com/"} {
		t.Run(home, func(t *testing.T) {
			s, h, user := previewApp(t)
			var photo bytes.Buffer
			if err := png.Encode(&photo, image.NewGray(image.Rect(0, 0, 3, 2))); err != nil {
				t.Fatal(err)
			}
			var calls []string
			s.readPreview = func(ctx context.Context, u *url.URL, kind previewKind) ([]byte, string) {
				if _, ok := ctx.Deadline(); !ok {
					t.Fatal("unbounded fetch")
				}
				calls = append(calls, u.String())
				if kind == previewPhoto {
					return photo.Bytes(), "image/png"
				}
				return []byte(`<!doctype html><html><head><title>Fallback</title>
					<meta property=og:title content="Today's picks &amp; news">
					<meta content='An editor’s selection' name=twitter:description>
					<meta property=og:image content='images/picks.png'></head></html>`), "text/html"
			}
			id := previewText(t, h, user.Token, "Today: “"+home+"”,")
			assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/messages", "", user.Token), 200)
			assertStatus(t, previewPost(t, h, user.Token, id, strings.TrimSuffix(home, "/")), 404)
			if len(calls) != 0 {
				t.Fatal("network without explicit POST for the exact original token")
			}
			w := previewPost(t, h, user.Token, id, home)
			assertStatus(t, w, 200)
			assertJSONKeys(t, w.Body.Bytes(), "link preview", []string{"title", "description", "image"})
			var card linkPreview
			decodeResponse(t, w, &card)
			if card.Title != "Today's picks & news" || card.Description != "An editor’s selection" || card.Image == nil || card.Image.Type != "image/png" {
				t.Fatalf("card = %+v", card)
			}
			im, err := png.Decode(bytes.NewReader(card.Image.Data))
			if err != nil || im.Bounds() != image.Rect(0, 0, 3, 2) {
				t.Fatal("invalid response raster", err)
			}
			assertBodyContains(t, w, `"data":"`+base64.StdEncoding.EncodeToString(card.Image.Data)+`"`)
			if fmt.Sprint(calls) != fmt.Sprint([]string{home, home + "images/picks.png"}) || w.Header().Get("Cache-Control") != "no-store" {
				t.Fatal(calls, w.Header())
			}
			s.readPreview = func(context.Context, *url.URL, previewKind) ([]byte, string) {
				return []byte("<title>" + strings.TrimSuffix(home, "/") + "</title><body>not metadata"), "text/html"
			}
			assertStatus(t, previewPost(t, h, user.Token, id, home), 422) // no stale card or invented host title
		})
	}
}

func TestLinkPreviewRequiresLiveExactTokenBeforeFetch(t *testing.T) {
	s, h, user := previewApp(t)
	s.readPreview = func(context.Context, *url.URL, previewKind) ([]byte, string) {
		t.Fatal("unexpected network")
		return nil, ""
	}
	const raw = "https://news.publicsite.com/page"
	id := previewText(t, h, user.Token, `Read https://other.publicsite.com/?q=`+raw+` not `+raw+`-new`)
	path := "/api/v1/messages/" + id + "/link-preview"
	assertStatus(t, previewPost(t, h, "", id, raw), 401)
	assertStatus(t, authenticatedRequest(t, h, "GET", path, "", user.Token), 405)
	assertStatus(t, authenticatedRequest(t, h, "POST", path, "", user.Token), 415)
	for _, body := range []string{`{}`, `{"url":null}`, `{"url":"x","url":"y"}`, `{"url":"` + raw + `","extra":true}`} {
		assertStatus(t, authenticatedRequest(t, h, "POST", path, body, user.Token), 400)
	}
	assertStatus(t, authenticatedRequest(t, h, "POST", path, `{"url":"`+strings.Repeat("a", 33<<10)+`"}`, user.Token), 413)
	req := httptest.NewRequest("POST", "http://127.0.0.1"+path, strings.NewReader(`{"url":"`+raw+`"}`))
	req.Header.Set("Authorization", "Bearer "+user.Token)
	req.Header.Set("Origin", "https://other.publicsite.com")
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)
	assertStatus(t, w, 403)
	for _, invalid := range []string{raw, "https://unrelated.publicsite.com/", "https://NEWS.publicsite.com/page-new"} {
		assertStatus(t, previewPost(t, h, user.Token, id, invalid), 404)
	}
	file, err := s.store.CreateFile(t.Context(), "Device", "test.txt", "text/plain", strings.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	assertStatus(t, previewPost(t, h, user.Token, file.ID, raw), 404)
	id = previewText(t, h, user.Token, raw)
	if _, err := s.store.db.Exec(`INSERT INTO retractions(message_id) VALUES (?)`, id); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, previewPost(t, h, user.Token, id, raw), 404) // intent committed, message row still present
}

type previewRequestBody struct {
	io.Reader
	onRead func()
}

func (b *previewRequestBody) Read(p []byte) (int, error) {
	if b.onRead != nil {
		b.onRead()
		b.onRead = nil
	}
	return b.Reader.Read(p)
}

func TestLinkPreviewDeviceRevokedWhileReadingRequest(t *testing.T) {
	s, h, user := previewApp(t)
	peer := previewJoin(t, h)
	const raw = "https://youtu.be/jNQXAC9IVRw"
	id := previewText(t, h, user.Token, raw)
	body := &previewRequestBody{strings.NewReader(`{"url":"` + raw + `"}`), func() {
		if err := s.store.DeleteDevice(t.Context(), peer.Device.ID, user.Device.ID); err != nil {
			t.Fatal(err)
		}
	}}
	req := httptest.NewRequest("POST", "http://127.0.0.1/api/v1/messages/"+id+"/link-preview", body)
	req.Header.Set("Authorization", "Bearer "+user.Token)
	req.Header.Set("Content-Type", "application/json")
	s.readPreview = func(context.Context, *url.URL, previewKind) ([]byte, string) {
		t.Fatal("network after revocation")
		return nil, ""
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, req)
	assertStatus(t, w, 401)
}

func TestLinkPreviewRechecksBeforeImageAndPublication(t *testing.T) {
	for _, action := range []string{"edit", "recall", "revoke"} {
		for _, during := range []previewKind{previewHTML, previewPhoto, previewJSON, previewWatchHead} {
			t.Run(fmt.Sprintf("%s/%s", action, during), func(t *testing.T) {
				raw := "http://news.publicsite.com/report"
				if during == previewJSON || during == previewWatchHead {
					raw = "https://youtu.be/jNQXAC9IVRw?si=secret"
				}
				s, h, user := previewApp(t)
				peer := previewJoin(t, h)
				id := previewText(t, h, peer.Token, raw)
				n := 0
				s.readPreview = func(ctx context.Context, _ *url.URL, kind previewKind) ([]byte, string) {
					n++
					if kind == during {
						var err error
						switch action {
						case "edit":
							_, err = s.store.EditText(ctx, peer.Device.ID, id, "no link any more", 0)
						case "recall":
							err = s.store.RetractMessage(ctx, peer.Device.ID, id)
						case "revoke":
							err = s.store.DeleteDevice(ctx, peer.Device.ID, user.Device.ID)
						}
						if err != nil {
							t.Fatal(err)
						}
					}
					if kind == previewJSON {
						return []byte(`{"title":"Old information"}`), "application/json"
					}
					return []byte(`<title>Old information</title><meta property=og:image content=/image>`), "text/html"
				}
				w := previewPost(t, h, user.Token, id, raw)
				want := 404
				if action == "revoke" {
					want = 401
				}
				assertStatus(t, w, want)
				wantCalls := 1
				if during == previewPhoto || during == previewWatchHead {
					wantCalls = 2
				}
				if strings.Contains(w.Body.String(), "Old information") || n != wantCalls {
					t.Fatal(n, w.Body.String())
				}
			})
		}
	}
}

func TestLinkPreviewConcurrencyAndCancellation(t *testing.T) {
	s, h, user := previewApp(t)
	const raw = "http://news.publicsite.com/"
	const video = "https://www.youtube.com/watch?v=jNQXAC9IVRw"
	id := previewText(t, h, user.Token, raw+" "+video)
	started := make(chan struct{}, 4)
	s.readPreview = func(ctx context.Context, _ *url.URL, _ previewKind) ([]byte, string) {
		started <- struct{}{}
		<-ctx.Done()
		return nil, ""
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan struct{}, 4)
	for i := range 4 {
		first, second := raw, video
		if i%2 == 1 {
			first, second = second, first
		}
		peer := previewJoin(t, h)
		req := httptest.NewRequestWithContext(ctx, "POST", "http://127.0.0.1/api/v1/messages/"+id+"/link-preview", strings.NewReader(`{"url":"`+first+`"}`))
		req.Header.Set("Authorization", "Bearer "+peer.Token)
		req.Header.Set("Content-Type", "application/json")
		go func() { h.ServeHTTP(httptest.NewRecorder(), req); done <- struct{}{} }()
		select {
		case <-started:
		case <-time.After(time.Second * 2):
			t.Fatal("fetch did not start")
		}
		assertStatus(t, previewPost(t, h, peer.Token, id, second), 429)
	}
	assertStatus(t, previewPost(t, h, user.Token, id, raw), 429)
	cancel()
	for range 4 {
		select {
		case <-done:
		case <-time.After(time.Second * 2):
			t.Fatal("cancel did not release work")
		}
	}
	s.readPreview = func(context.Context, *url.URL, previewKind) ([]byte, string) {
		return []byte(`<title>Available again</title>`), "text/html"
	}
	w := previewPost(t, h, user.Token, id, raw)
	assertStatus(t, w, 200)
	assertBodyContains(t, w, `"image":null`)
}

// One switch for the whole server: off by default, set by any device, read by every device.
func TestLinkPreviewsAreOneServerSwitch(t *testing.T) {
	s := &server{store: openTestStore(t), logger: log.New(io.Discard, "", 0), now: time.Now}
	h := s.routes(boundaryPolicy{})
	first, second := previewJoin(t, h), previewJoin(t, h)
	fetched := 0
	s.readPreview = func(context.Context, *url.URL, previewKind) ([]byte, string) {
		fetched++
		return []byte(`<title>Page</title>`), "text/html"
	}
	id := previewText(t, h, first.Token, "https://example.com/")
	shows := func(token string, want bool) {
		t.Helper()
		var session struct {
			LinkPreviews *bool `json:"link_previews"`
		}
		w := authenticatedRequest(t, h, "GET", "/api/v1/session", "", token)
		assertStatus(t, w, 200)
		decodeResponse(t, w, &session)
		if session.LinkPreviews == nil || *session.LinkPreviews != want {
			t.Fatalf("session link_previews = %v, want %v", session.LinkPreviews, want)
		}
	}
	set := func(token, body string, want int) {
		t.Helper()
		assertStatus(t, authenticatedRequest(t, h, "PUT", "/api/v1/settings/link-previews", body, token), want)
	}

	shows(second.Token, false)
	w := previewPost(t, h, second.Token, id, "https://example.com/")
	assertStatus(t, w, 403)
	assertBodyContains(t, w, "link_previews_off")
	set(first.Token, `{"enabled":null}`, 400)
	set(first.Token, `{"enabled":true,"other":1}`, 400)
	set("", `{"enabled":true}`, 401)
	if fetched != 0 {
		t.Fatalf("fetched %d pages while previews were off", fetched)
	}

	set(first.Token, `{"enabled":true}`, 200)
	shows(second.Token, true)
	assertStatus(t, previewPost(t, h, second.Token, id, "https://example.com/"), 200)
	if fetched == 0 {
		t.Fatal("no fetch after previews were turned on")
	}

	set(second.Token, `{"enabled":false}`, 200)
	shows(first.Token, false)
	assertStatus(t, previewPost(t, h, first.Token, id, "https://example.com/"), 403)
}
