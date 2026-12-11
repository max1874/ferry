package webui

import (
	"bytes"
	"image/png"
	"net/http"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"
)

func TestHandlerServesIconAndReferencesItFromPage(t *testing.T) {
	handler := Handler()

	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	if page.Code != http.StatusOK {
		t.Fatalf("page status = %d", page.Code)
	}
	for _, reference := range []string{"/ferry-icon-64.png", "/ferry-icon-256.png", `rel="icon"`, `rel="apple-touch-icon"`} {
		if !strings.Contains(page.Body.String(), reference) {
			t.Errorf("page does not reference %q", reference)
		}
	}

	for path, expectedSize := range map[string]int{"/ferry-icon-64.png": 64, "/ferry-icon-256.png": 256} {
		icon := httptest.NewRecorder()
		handler.ServeHTTP(icon, httptest.NewRequest(http.MethodGet, path, nil))
		if icon.Code != http.StatusOK {
			t.Errorf("%s status = %d", path, icon.Code)
			continue
		}
		if contentType := icon.Header().Get("Content-Type"); contentType != "image/png" {
			t.Errorf("%s Content-Type = %q", path, contentType)
		}
		config, err := png.DecodeConfig(bytes.NewReader(icon.Body.Bytes()))
		if err != nil {
			t.Errorf("decode %s: %v", path, err)
		} else if config.Width != expectedSize || config.Height != expectedSize {
			t.Errorf("%s dimensions = %dx%d, want %dx%d", path, config.Width, config.Height, expectedSize, expectedSize)
		}
	}
}

func TestHandlerServesDeviceIconLicense(t *testing.T) {
	license := httptest.NewRecorder()
	Handler().ServeHTTP(license, httptest.NewRequest(http.MethodGet, "/tabler-icons-LICENSE.txt", nil))
	if license.Code != http.StatusOK || !strings.Contains(license.Body.String(), "Copyright (c) 2020-2026 Paweł Kuna") || !strings.Contains(license.Body.String(), "MIT License") {
		t.Fatalf("Tabler license status = %d, body = %q", license.Code, license.Body.String())
	}
}

func TestAssetsRevalidateInsteadOfDownloadingAgain(t *testing.T) {
	handler := Handler()
	for _, path := range []string{"/", "/app.js", "/app.css", "/theme.css"} {
		first := httptest.NewRecorder()
		handler.ServeHTTP(first, httptest.NewRequest(http.MethodGet, path, nil))
		tag := first.Header().Get("ETag")
		if first.Code != http.StatusOK || tag == "" || first.Header().Get("Cache-Control") != "no-cache" || first.Body.Len() == 0 {
			t.Fatalf("%s: status %d, ETag %q, Cache-Control %q", path, first.Code, tag, first.Header().Get("Cache-Control"))
		}
		request := httptest.NewRequest(http.MethodGet, path, nil)
		request.Header.Set("If-None-Match", tag)
		again := httptest.NewRecorder()
		handler.ServeHTTP(again, request)
		if again.Code != http.StatusNotModified || again.Body.Len() != 0 {
			t.Fatalf("%s: unchanged file answered %d with %d bytes", path, again.Code, again.Body.Len())
		}
		request = httptest.NewRequest(http.MethodGet, path, nil)
		request.Header.Set("If-None-Match", `"another-build"`)
		changed := httptest.NewRecorder()
		handler.ServeHTTP(changed, request)
		if changed.Code != http.StatusOK || changed.Body.Len() == 0 {
			t.Fatalf("%s: a different build's tag answered %d", path, changed.Code)
		}
	}
}

// The embedded entry page is the complete application: merging independently
// split modules must not duplicate controls or load a missing script.
func TestEntryPageHasUniqueControlsAndServesItsScripts(t *testing.T) {
	handler := Handler()
	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	seen := make(map[string]bool)
	for _, match := range regexp.MustCompile(`\sid="([^"]+)"`).FindAllStringSubmatch(page.Body.String(), -1) {
		if seen[match[1]] {
			t.Errorf("duplicate control ID %q", match[1])
		}
		seen[match[1]] = true
	}
	scripts := regexp.MustCompile(`<script[^>]+src="([^"]+)"`).FindAllStringSubmatch(page.Body.String(), -1)
	if len(scripts) == 0 {
		t.Fatal("entry page has no application scripts")
	}
	seen = make(map[string]bool)
	for _, match := range scripts {
		path := match[1]
		if seen[path] {
			t.Errorf("duplicate script %q", path)
		}
		seen[path] = true
		asset := httptest.NewRecorder()
		handler.ServeHTTP(asset, httptest.NewRequest(http.MethodGet, path, nil))
		if asset.Code != http.StatusOK || asset.Body.Len() == 0 {
			t.Errorf("script %s: status %d, bytes %d", path, asset.Code, asset.Body.Len())
		}
	}
}
