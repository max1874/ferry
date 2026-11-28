package ferry

import (
	"mime"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPlaybackAudioType(t *testing.T) {
	for _, tc := range []struct{ canonical, aliases, extensions string }{
		{"audio/mp4", "audio/m4a audio/x-m4a", ".m4a"},
		{"audio/mpeg", "audio/mp3 audio/x-mp3", ".mp3"},
		{"audio/aac", "audio/x-aac", ".aac"},
		{"audio/wav", "audio/wave audio/x-wav audio/vnd.wave", ".wav"},
		{"audio/ogg", "audio/opus", ".ogg .oga .opus"},
		{"audio/flac", "audio/x-flac", ".flac"},
		{"audio/webm", "", ".weba"},
	} {
		for _, mediaType := range strings.Fields(tc.canonical + " " + tc.aliases) {
			file := FileInfo{Name: "unlabelled.bin", MediaType: strings.ToUpper(mediaType) + "; codecs=custom"}
			if got := playbackAudioType(&file); got != tc.canonical {
				t.Errorf("%q: got %q, want %q", file.MediaType, got, tc.canonical)
			}
		}
		for _, ext := range strings.Fields(tc.extensions) {
			file := FileInfo{Name: "recording" + strings.ToUpper(ext), MediaType: "application/octet-stream"}
			if got := playbackAudioType(&file); got != tc.canonical {
				t.Errorf("%q: got %q, want %q", file.Name, got, tc.canonical)
			}
		}
	}
	for _, file := range []FileInfo{
		{Name: "page.mp3", MediaType: "text/html"},
		{Name: "song.mp3.html", MediaType: "application/octet-stream"},
		{Name: "movie.mp4", MediaType: "application/octet-stream"},
		{Name: "movie.weba", MediaType: "video/webm"},
		{Name: "recording", MediaType: "audio/unknown"},
		{Name: "recording", MediaType: "audio/mp4; malformed"},
	} {
		if got := playbackAudioType(&file); got != "" {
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
	d := newDownloadTest(t, "ordinary file")
	a := newExportTestTimeline(t, d, d.phone.Token, "Audio")
	const name, body = "Recording.M4A", "0123456789"
	m, err := d.store.CreateFileForDevice(withTimeline(t.Context(), a), d.owner.Device, name, "application/octet-stream", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	u := d.linkAt(t, "/api/v1/timelines/"+a+"/files/"+m.ID+"/link")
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
		if err != nil || disp != "attachment" || params["filename"] != name || h.Get("Content-Type") != "audio/mp4" || h.Get("Accept-Ranges") != "bytes" || h.Get("Content-Length") != tc.length || h.Get("Content-Range") != tc.span || w.Body.String() != tc.body {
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
	if w.Body.String() != body || w.Result().Header.Get("Content-Type") != "application/octet-stream" {
		t.Fatal("playback altered ordinary downloads")
	}
	d.state(t, u, "pending")
	assertStatus(t, d.byteRequest(t, "GET", u, ""), http.StatusOK)
	d.state(t, u, "sent")
}

func TestDownloadLinkRefusesNonAudioPlayback(t *testing.T) {
	d := newDownloadTest(t, "private notes")
	u := d.link(t)
	w := d.byteRequest(t, "GET", u+"?play=1", "bytes=0-")
	assertStatus(t, w, http.StatusUnsupportedMediaType)
	if errorCode(t, w) != "unsupported_media_type" || strings.Contains(w.Body.String(), "private notes") || w.Result().Header.Get("Content-Disposition") != "" {
		t.Fatalf("unexpected non-audio response: %v, %q", w.Result().Header, w.Body.String())
	}
	d.state(t, u, "pending")
}

func TestDownloadLinkPlaybackRechecksAdmission(t *testing.T) {
	for _, loss := range []string{"recall", "expiry", "issuer", "timeline"} {
		t.Run(loss, func(t *testing.T) {
			d := newDownloadTest(t, "unrelated")
			a := newExportTestTimeline(t, d, d.phone.Token, "Audio")
			base := "/api/v1/timelines/" + a
			m, err := d.store.CreateFileForDevice(withTimeline(t.Context(), a), d.owner.Device, "clip", "audio/mpeg", strings.NewReader("clip"))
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
				d.now = d.now.Add(downloadLinkLifetime)
			case "issuer":
				assertStatus(t, authenticatedRequest(t, d, "DELETE", "/api/v1/devices/"+d.phone.Device.ID, "", d.owner.Token), 204)
			case "timeline":
				rev := getExportAt(t, d, d.phone.Token, base+"/export", "").Revision
				assertStatus(t, authenticatedRequest(t, d, "DELETE", base, catalogPhrase("Delete timeline", rev), d.owner.Token), 200)
			}
			for _, method := range []string{"HEAD", "GET"} {
				assertStatus(t, d.byteRequest(t, method, u, "bytes=2-"), http.StatusNotFound)
			}
		})
	}
}
