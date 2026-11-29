package webui

import (
	"bytes"
	"image/png"
	"io/fs"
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
	pageHTML := page.Body.String()
	for _, reference := range []string{"/ferry-icon-64.png", "/ferry-icon-256.png", `rel="icon"`, `rel="apple-touch-icon"`} {
		if !strings.Contains(pageHTML, reference) {
			t.Errorf("page does not reference %q", reference)
		}
	}
	if count := strings.Count(pageHTML, `class="brand-mark" src="/ferry-icon-64.png"`); count != 1 {
		t.Errorf("brand icon count = %d", count)
	}
	if count := strings.Count(pageHTML, `class="welcome-mark" src="/ferry-icon-256.png"`); count != 2 {
		t.Errorf("welcome icon count = %d", count)
	}
	if strings.Contains(pageHTML, `class="brand-mark" aria-hidden="true">F<`) ||
		strings.Contains(pageHTML, `class="welcome-mark" aria-hidden="true">F<`) {
		t.Error("page still contains a letter icon placeholder")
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
		if !bytes.HasPrefix(icon.Body.Bytes(), []byte("\x89PNG\r\n\x1a\n")) {
			t.Errorf("%s response is not PNG data", path)
			continue
		}
		config, err := png.DecodeConfig(bytes.NewReader(icon.Body.Bytes()))
		if err != nil {
			t.Errorf("decode %s: %v", path, err)
		} else if config.Width != expectedSize || config.Height != expectedSize {
			t.Errorf("%s dimensions = %dx%d, want %dx%d", path, config.Width, config.Height, expectedSize, expectedSize)
		}
	}
}

func TestMessagesUseCompactUserBubbles(t *testing.T) {
	handler := Handler()

	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	if app.Code != http.StatusOK {
		t.Fatalf("app status = %d", app.Code)
	}
	javascript := app.Body.String()
	for _, contract := range []string{
		`body.className = "message-body"`,
		`sourceIcon.className = "message-source-icon"`,
		`article.classList.toggle("is-current-device", message.is_current_device === true)`,
		`article.append(head, body)`, // Shared message presentation; only timeline articles add the context actions.
		`article.append(actions)`,
	} {
		if !strings.Contains(javascript, contract) {
			t.Errorf("app.js does not contain bubble contract %q", contract)
		}
	}
	if strings.Contains(javascript, `avatar.className = "avatar"`) {
		t.Error("message renderer still creates the old avatar column")
	}

	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	if stylesheet.Code != http.StatusOK {
		t.Fatalf("stylesheet status = %d", stylesheet.Code)
	}
	css := stylesheet.Body.String()
	for _, contract := range []string{
		`.message { display: flex; flex-direction: column; align-items: flex-start; }`,
		`.message.is-current-device { align-items: flex-end; }`,
		`.message-head { display: flex; align-items: center; gap: 5px; margin: 0 9px 6px;`,
		`.message-body { max-width: 90%;`,
		`.message.is-current-device .message-body { border-radius: 24px 24px 8px; }`,
		`.message-source-icon .device-icon { width: 13px;`,
	} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain bubble contract %q", contract)
		}
	}
	if strings.Contains(css, `grid-template-columns: 34px minmax(0, 1fr)`) {
		t.Error("stylesheet still contains the old avatar-column layout")
	}
}

func TestAuthenticatedGrokGeometryOwnsThePageShell(t *testing.T) {
	handler := Handler()
	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	if stylesheet.Code != http.StatusOK {
		t.Fatalf("stylesheet status = %d", stylesheet.Code)
	}

	css := stylesheet.Body.String()
	for _, contract := range []string{
		`.sidebar {`,
		`width: 257px;`,
		`--content-left: 257px;`,
		`.conversation { width: calc(100% - var(--content-left));`,
		`.messages { width: min(704px, 100%);`,
		`.composer { width: min(752px, 100%); min-height: 60px;`,
		`border-radius: 999px;`,
		`--base: #050505;`,
	} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain authenticated Grok geometry %q", contract)
		}
	}

	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	html := page.Body.String()
	for _, contract := range []string{`id="sidebar"`, `>Timeline<`, `>Devices<`, `>Ferry Server<`} {
		if !strings.Contains(html, contract) {
			t.Errorf("page does not contain real Ferry sidebar contract %q", contract)
		}
	}
	row := strings.Index(html, `<div class="composer-row">`)
	text := strings.Index(html, `<textarea id="text"`)
	if row < 0 || text < row {
		t.Error("composer is not the authenticated Grok-style single row")
	}
}

func TestDevicesSidebarItemNavigatesMainContentInsteadOfOpeningDialog(t *testing.T) {
	handler := Handler()
	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	html := page.Body.String()
	for _, contract := range []string{`id="timeline-button"`, `id="device-button"`, `class="devices-page" id="devices-page" hidden`, `class="devices-content"`} {
		if !strings.Contains(html, contract) {
			t.Errorf("page does not contain Devices navigation contract %q", contract)
		}
	}
	if !strings.Contains(html, `<main class="devices-page" id="devices-page"`) || strings.Contains(html, `id="close-devices"`) {
		t.Error("Devices remains implemented as a disconnected modal surface")
	}

	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	javascript := app.Body.String()
	for _, contract := range []string{`function selectView(view)`, `timelineButton.addEventListener("click", () => selectView("timeline"))`, `selectView("devices")`, `devicesPage.hidden = !devicesActive`} {
		if !strings.Contains(javascript, contract) {
			t.Errorf("app.js does not contain Devices navigation contract %q", contract)
		}
	}
	// The image viewer is a dialog; only the Devices entry must navigate in place.
	_, openDevices, found := strings.Cut(javascript, `async function openDevices() {`)
	devicesBody, _, closed := strings.Cut(openDevices, "\n}")
	if !found || !closed || !strings.Contains(devicesBody, `selectView("devices")`) || strings.Contains(devicesBody, `.showModal(`) {
		t.Error("Devices navigation must select the main Devices page")
	}

	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	css := stylesheet.Body.String()
	for _, contract := range []string{`.devices-page { width: calc(100% - var(--content-left));`, `.devices-content { width: min(760px, 100%);`, `--content-left: 56px;`} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain Devices page contract %q", contract)
		}
	}
}

func TestStatusAndSettingsButtonsKeepTruthfulStyling(t *testing.T) {
	handler := Handler()
	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	if stylesheet.Code != http.StatusOK {
		t.Fatalf("stylesheet status = %d", stylesheet.Code)
	}

	css := stylesheet.Body.String()
	for _, contract := range []string{
		`.connection::before { width: 6px; height: 6px; content: ""; border-radius: 50%; background: currentColor; }`,
		`.secondary {`,
		`background: var(--raised);`,
		`border: 1px solid var(--border);`,
	} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain truthful control contract %q", contract)
		}
	}
	if strings.Contains(css, `.connection::before`) && strings.Contains(css, `background: #41a65a`) {
		t.Error("connection indicator must not stay green while its text can say Offline")
	}
	if strings.Contains(css, `.device-button, .secondary`) {
		t.Error("settings button must not share the transparent sidebar-device styling")
	}
}

func TestPageOffersSeparatePhotoAndFilePickers(t *testing.T) {
	handler := Handler()
	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	if page.Code != http.StatusOK {
		t.Fatalf("page status = %d", page.Code)
	}

	html := page.Body.String()
	for _, contract := range []string{
		`id="attach"`,
		`aria-controls="attachment-menu"`,
		`id="choose-photos"`,
		`id="photo" accept="image/*,video/*" multiple`,
		`id="choose-files"`,
		`id="file" multiple hidden`,
	} {
		if !strings.Contains(html, contract) {
			t.Errorf("page does not contain attachment contract %q", contract)
		}
	}
	if strings.Contains(html, `id="file" accept=`) {
		t.Error("general file picker must remain unrestricted")
	}
}

func TestEmbeddedScriptsAvoidNativeDialogs(t *testing.T) {
	// beforeunload is a platform navigation safeguard, not an application dialog.
	nativeCall := regexp.MustCompile(`(^|[^.$\w])((window|globalThis)\s*\.\s*)?(alert|confirm|prompt)\s*\(`)
	err := fs.WalkDir(assets, "assets", func(path string, entry fs.DirEntry, err error) error {
		if err != nil || entry.IsDir() || !strings.HasSuffix(path, ".js") {
			return err
		}
		script, err := assets.ReadFile(path)
		if err != nil {
			return err
		}
		if nativeCall.Match(script) {
			t.Errorf("%s calls a native dialog; use Ferry's app dialog instead", path)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestEditableComposerOffersFilesOnlyForImagesOrOptedInOversizedPastes(t *testing.T) {
	handler := Handler()
	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	if app.Code != http.StatusOK {
		t.Fatalf("app status = %d", app.Code)
	}

	javascript := app.Body.String()
	for _, contract := range []string{
		`textInput.addEventListener("paste",`,
		`const image = pastedImage(event)`,
		`if (image) {`,
		`event.preventDefault()`,
		`stageAttachments([image])`,
	} {
		if !strings.Contains(javascript, contract) {
			t.Errorf("app.js does not contain pasted-image contract %q", contract)
		}
	}
	pasteStart := strings.Index(javascript, `textInput.addEventListener("paste",`)
	if pasteStart < 0 {
		t.Fatal("paste handler start is missing")
	}
	pasteEnd := strings.Index(javascript[pasteStart:], `textInput.addEventListener("keydown"`)
	if pasteEnd < 0 {
		t.Fatal("paste handler end is missing")
	}
	pasteHandler := javascript[pasteStart : pasteStart+pasteEnd]
	// On a live, editable composer, small and opted-out text pastes retain the
	// browser default. Other contexts can reject paste up front. In Ask mode
	// oversized input must suppress the default before the wait.
	textPath := strings.Index(pasteHandler, `stageAttachments([image]);`)
	if textPath < 0 {
		t.Fatal("missing image handling")
	}
	textHandler := pasteHandler[textPath:]
	for _, step := range []string{`!preferences['offer-long-paste']`, `getData('text/plain')`, `new Blob([text]).size <= 65536`, `event.preventDefault();`, `requestConfirmation(`} {
		_, rest, ok := strings.Cut(textHandler, step)
		if !ok {
			t.Fatalf("oversized text paste path missing or out of order: %s", step)
		}
		textHandler = rest
	}
}

func TestComposerUsesReadableImagePreviewAndCompactFileChip(t *testing.T) {
	handler := Handler()
	page := httptest.NewRecorder()
	handler.ServeHTTP(page, httptest.NewRequest(http.MethodGet, "/", nil))
	for _, contract := range []string{`id="attachment-queue"`, `class="file-preview"`, `class="file-kind-icon"`, `class="remove-file"`} {
		if !strings.Contains(page.Body.String(), contract) {
			t.Errorf("page does not contain attachment-chip contract %q", contract)
		}
	}

	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	for _, contract := range []string{`URL.revokeObjectURL(previewURL)`, `URL.createObjectURL(file)`, `composer.classList.toggle("has-attachment", count > 0)`, `chip.classList.add("is-image")`, `image.currentSrc === previewURL`} {
		if !strings.Contains(app.Body.String(), contract) {
			t.Errorf("app.js does not contain attachment-preview contract %q", contract)
		}
	}

	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	for _, contract := range []string{`.composer.has-attachment { border-radius: 32px; }`, `.file-chip { position: relative; width: fit-content;`, `.file-preview { display: none; width: auto; height: auto; max-width: 220px; max-height: 96px; object-fit: contain;`, `.file-chip.is-image { width: fit-content; height: auto; min-height: 40px; padding: 3px;`, `.file-chip.is-image:hover button`} {
		if !strings.Contains(stylesheet.Body.String(), contract) {
			t.Errorf("stylesheet does not contain attachment-chip contract %q", contract)
		}
	}
}

func TestCSSKeepsCompatibilityFallbacks(t *testing.T) {
	handler := Handler()
	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	if stylesheet.Code != http.StatusOK {
		t.Fatalf("stylesheet status = %d", stylesheet.Code)
	}

	css := stylesheet.Body.String()
	if strings.Contains(css, ":has(") {
		t.Error("empty-timeline layout must not depend on :has() support")
	}
	for _, contract := range []string{
		`background: var(--raised); background: color-mix`,
		`border: 1px solid #dcaaa6; border-color: color-mix`,
	} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain compatibility contract %q", contract)
		}
	}
}

func TestComposerFocusStaysOnRoundedContainer(t *testing.T) {
	handler := Handler()
	stylesheet := httptest.NewRecorder()
	handler.ServeHTTP(stylesheet, httptest.NewRequest(http.MethodGet, "/app.css", nil))
	if stylesheet.Code != http.StatusOK {
		t.Fatalf("stylesheet status = %d", stylesheet.Code)
	}

	css := stylesheet.Body.String()
	if strings.Contains(css, `button:focus-visible, input:focus-visible, textarea:focus-visible`) {
		t.Error("textarea inherited the rectangular global focus outline")
	}
	for _, contract := range []string{
		`.composer:focus-within { border-color: var(--focus-border); }`,
		`textarea:focus-visible { outline: none; }`,
	} {
		if !strings.Contains(css, contract) {
			t.Errorf("stylesheet does not contain composer focus contract %q", contract)
		}
	}
}

func TestComposerRecomputesTextHeightAfterViewportChanges(t *testing.T) {
	handler := Handler()
	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	if app.Code != http.StatusOK {
		t.Fatalf("app status = %d", app.Code)
	}
	if !strings.Contains(app.Body.String(), `window.addEventListener("resize", resizeComposer)`) {
		t.Error("composer does not recompute textarea height after a viewport change")
	}
}

func TestWebUsesLicensedDeviceIconsInsteadOfInitials(t *testing.T) {
	handler := Handler()
	app := httptest.NewRecorder()
	handler.ServeHTTP(app, httptest.NewRequest(http.MethodGet, "/app.js", nil))
	if app.Code != http.StatusOK {
		t.Fatalf("app status = %d", app.Code)
	}
	javascript := app.Body.String()
	for _, contract := range []string{
		`X-Ferry-Device-Kind`,
		`message.sender_kind`,
		`createDeviceIcon(device.kind)`,
		`iphone:`, `ipad:`, `mac:`, `android:`, `windows:`, `browser:`,
	} {
		if !strings.Contains(javascript, contract) {
			t.Errorf("app.js does not contain device icon contract %q", contract)
		}
	}
	if strings.Contains(javascript, `sender_name.slice(0, 1)`) {
		t.Error("message avatar still renders the sender initial")
	}

	license := httptest.NewRecorder()
	handler.ServeHTTP(license, httptest.NewRequest(http.MethodGet, "/tabler-icons-LICENSE.txt", nil))
	if license.Code != http.StatusOK || !strings.Contains(license.Body.String(), "Copyright (c) 2020-2026 Paweł Kuna") || !strings.Contains(license.Body.String(), "MIT License") {
		t.Fatalf("Tabler license status = %d, body = %q", license.Code, license.Body.String())
	}
}

func TestAssetsRevalidateInsteadOfDownloadingAgain(t *testing.T) {
	handler := Handler()
	for _, path := range []string{"/", "/app.js", "/app.css"} {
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
