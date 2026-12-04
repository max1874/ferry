package ferry

import (
	"mime"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestPlaybackMediaType(t *testing.T) {
	for _, tc := range []struct{ canonical, aliases, extensions string }{
		{"audio/mp4", "audio/m4a audio/x-m4a", ".m4a"},
		{"audio/mpeg", "audio/mp3 audio/x-mp3", ".mp3"},
		{"audio/aac", "audio/x-aac", ".aac"},
		{"audio/wav", "audio/wave audio/x-wav audio/vnd.wave", ".wav"},
		{"audio/ogg", "audio/opus", ".ogg .oga .opus"},
		{"audio/flac", "audio/x-flac", ".flac"},
		{"audio/webm", "", ".weba"},
		{"video/mp4", "video/x-m4v", ".mp4 .m4v"},
		{"video/webm", "", ".webm"},
		{"video/ogg", "", ".ogv"},
		{"video/quicktime", "", ".mov .qt"},
	} {
		for _, mediaType := range strings.Fields(tc.canonical + " " + tc.aliases) {
			file := FileInfo{Name: "misleading.weba", MediaType: strings.ToUpper(mediaType) + "; codecs=custom"}
			if got := playbackMediaType(&file); got != tc.canonical {
				t.Errorf("%q: got %q, want %q", file.MediaType, got, tc.canonical)
			}
		}
		for _, ext := range strings.Fields(tc.extensions) {
			file := FileInfo{Name: "recording" + strings.ToUpper(ext), MediaType: "application/octet-stream"}
			if got := playbackMediaType(&file); got != tc.canonical {
				t.Errorf("%q: got %q, want %q", file.Name, got, tc.canonical)
			}
		}
	}
	for _, file := range []FileInfo{
		{Name: "page.mp3", MediaType: "text/html"},
		{Name: "movie.mkv", MediaType: "application/octet-stream"},
		{Name: "movie.mkv", MediaType: "video/mp4"},
		{Name: "movie", MediaType: "video/matroska"},
		{Name: "movie", MediaType: "video/x-matroska"},
		{Name: "song.mp3.html", MediaType: "application/octet-stream"},
		{Name: "movie.mp4", MediaType: "text/html"},
		{Name: "movie.mp4", MediaType: "video/unknown"},
		{Name: "movie.avi", MediaType: "application/octet-stream"},
		{Name: "recording", MediaType: "audio/unknown"},
		{Name: "recording", MediaType: "audio/mp4; malformed"},
	} {
		if got := playbackMediaType(&file); got != "" {
			t.Errorf("%q %q: unexpectedly playable as %q", file.Name, file.MediaType, got)
		}
	}
}

func (d *downloadTest) byteRequest(t *testing.T, method, url, byteRange string) *httptest.ResponseRecorder {
	t.Helper()
	r := httptest.NewRequest(method, "http://localhost"+url, nil)
	if byteRange != "" {
		r.Header.Set("Range", byteRange)
	}
	w := httptest.NewRecorder()
	d.ServeHTTP(w, r)
	h := w.Result().Header // committed headers, including ServeContent errors
	if h.Get("Cache-Control") != "no-store" || h.Get("X-Content-Type-Options") != "nosniff" {
		t.Fatalf("%s %s: missing ticket protections: %v", method, byteRange, h)
	}
	return w
}

func TestDownloadLinkAudioPlayback(t *testing.T) {
	checkPlaybackDownload(t, "Recording.M4A", "application/octet-stream", "audio/mp4")
}

func TestDownloadLinkVideoPlayback(t *testing.T) {
	checkPlaybackDownload(t, "Clip.m4v", "video/x-m4v", "video/mp4")
}

func checkPlaybackDownload(t *testing.T, name, storedType, playbackType string) {
	t.Helper()
	d := newDownloadTest(t, "ordinary file")
	const body = "0123456789"
	m, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, name, storedType, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	u := d.linkAt(t, "/api/v1/files/"+m.ID+"/link")
	for _, tc := range []struct {
		method, byteRange  string
		code               int
		length, span, body string
	}{
		{"HEAD", "", 200, "10", "", ""},
		{"HEAD", "bytes=2-4", 206, "3", "bytes 2-4/10", ""},
		{"GET", "bytes=2-4", 206, "3", "bytes 2-4/10", "234"},
		{"GET", "bytes=-2", 206, "2", "bytes 8-9/10", "89"},
		{"GET", "", 200, "10", "", body},
	} {
		w := d.byteRequest(t, tc.method, u+"?play=1", tc.byteRange)
		assertStatus(t, w, tc.code)
		h := w.Result().Header
		disp, params, err := mime.ParseMediaType(h.Get("Content-Disposition"))
		if err != nil || disp != "attachment" || params["filename"] != name || h.Get("Content-Type") != playbackType || h.Get("Accept-Ranges") != "bytes" || h.Get("Content-Length") != tc.length || h.Get("Content-Range") != tc.span || w.Body.String() != tc.body {
			t.Errorf("%s %s: headers %v, body %q", tc.method, tc.byteRange, h, w.Body.String())
		}
		d.state(t, u, "pending")
	}
	w := d.byteRequest(t, "GET", u+"?play=1", "bytes=10-")
	assertStatus(t, w, http.StatusRequestedRangeNotSatisfiable)
	if span := w.Result().Header.Get("Content-Range"); span != "bytes */10" {
		t.Errorf("unsatisfiable Content-Range = %q", span)
	}
	d.state(t, u, "pending")

	// The original byte URL still ignores Range probes and counts full GETs.
	w = d.byteRequest(t, "GET", u, "bytes=0-0")
	assertStatus(t, w, http.StatusOK)
	if w.Body.String() != body || w.Result().Header.Get("Content-Type") != storedType {
		t.Fatal("playback altered ordinary downloads")
	}
	d.state(t, u, "pending")
	assertStatus(t, d.byteRequest(t, "GET", u, ""), http.StatusOK)
	d.state(t, u, "sent")
}

func TestDownloadLinkRefusesNonMediaPlayback(t *testing.T) {
	d := newDownloadTest(t, "ordinary file")
	m, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, "clip.mp4", "text/html", strings.NewReader("private notes"))
	if err != nil {
		t.Fatal(err)
	}
	u := d.linkAt(t, m.File.DownloadURL+"/link")
	w := d.byteRequest(t, "GET", u+"?play=1", "bytes=0-")
	assertStatus(t, w, http.StatusUnsupportedMediaType)
	if errorCode(t, w) != "unsupported_media_type" || strings.Contains(w.Body.String(), "private notes") || w.Result().Header.Get("Content-Disposition") != "" {
		t.Fatalf("unexpected non-media response: %v, %q", w.Result().Header, w.Body.String())
	}
	d.state(t, u, "pending")
}

func TestDownloadLinkPlaybackRechecksAdmission(t *testing.T) {
	for _, loss := range []string{"recall", "expiry", "issuer"} {
		t.Run(loss, func(t *testing.T) {
			d := newDownloadTest(t, "unrelated")
			base := "/api/v1"
			m, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, "clip", "audio/mpeg", strings.NewReader("clip"))
			if err != nil {
				t.Fatal(err)
			}
			u := d.linkAt(t, base+"/files/"+m.ID+"/link") + "?play=1"
			w := d.byteRequest(t, "GET", u, "bytes=0-1")
			assertStatus(t, w, http.StatusPartialContent)
			switch loss {
			case "recall":
				assertStatus(t, authenticatedRequest(t, d, "DELETE", base+"/messages/"+m.ID, "", d.owner.Token), 200)
			case "expiry":
				d.now = d.now.Add(playbackLinkIdle)
			case "issuer":
				assertStatus(t, authenticatedRequest(t, d, "DELETE", "/api/v1/devices/"+d.phone.Device.ID, "", d.owner.Token), 204)
			}
			for _, method := range []string{"HEAD", "GET"} {
				assertStatus(t, d.byteRequest(t, method, u, "bytes=2-"), http.StatusNotFound)
			}
		})
	}
}

func TestMatroskaRemainsOriginalDownloadOnly(t *testing.T) {
	d := newDownloadTest(t, "ordinary")
	m, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, "original.mkv", "video/x-matroska", strings.NewReader("original bytes"))
	if err != nil {
		t.Fatal(err)
	}
	u := d.linkAt(t, m.File.DownloadURL+"/link")
	assertStatus(t, d.byteRequest(t, "GET", u+"?play=1", "bytes=0-"), http.StatusUnsupportedMediaType)
	d.state(t, u, "pending")
	w := d.byteRequest(t, "GET", u, "")
	assertStatus(t, w, 200)
	if w.Body.String() != "original bytes" || w.Header().Get("Content-Type") != "video/x-matroska" {
		t.Fatal("changed original")
	}
	d.state(t, u, "sent")
}

// A player keeps reading ranges long after the five-minute admission window.
func TestDownloadLinkPlaybackKeepsLinkWhilePlaying(t *testing.T) {
	d := newDownloadTest(t, "unrelated")
	m, err := d.store.CreateFileForDevice(t.Context(), d.owner.Device, "voice.m4a", "audio/mp4", strings.NewReader("voice note"))
	if err != nil {
		t.Fatal(err)
	}
	u := d.linkAt(t, "/api/v1/files/"+m.ID+"/link")
	play := u + "?play=1"
	assertStatus(t, d.byteRequest(t, "GET", play, "bytes=0-1"), http.StatusPartialContent)
	for elapsed := time.Duration(0); elapsed+playbackLinkIdle-time.Minute < playbackLinkLimit; elapsed += playbackLinkIdle - time.Minute {
		d.now = d.now.Add(playbackLinkIdle - time.Minute)
		assertStatus(t, d.byteRequest(t, "GET", play, "bytes=2-3"), http.StatusPartialContent)
	}
	d.now = d.now.Add(playbackLinkIdle)
	assertStatus(t, d.byteRequest(t, "GET", play, "bytes=2-3"), http.StatusNotFound)

	// Ordinary downloads never extend a link.
	u = d.linkAt(t, "/api/v1/files/"+m.ID+"/link")
	d.now = d.now.Add(downloadLinkLifetime - time.Minute)
	assertStatus(t, d.byteRequest(t, "GET", u, "bytes=0-1"), http.StatusOK)
	d.now = d.now.Add(time.Minute)
	assertStatus(t, d.byteRequest(t, "GET", u, "bytes=0-1"), http.StatusNotFound)
}
