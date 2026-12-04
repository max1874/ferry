package ferry

import (
	"encoding/json"
	"net/http"
	"regexp"
	"testing"
)

func getExport(t *testing.T, h http.Handler, token, query string) exportPage {
	t.Helper()
	return getExportAt(t, h, token, "/api/v1/export", query)
}

func getExportAt(t *testing.T, h http.Handler, token, endpoint, query string) exportPage {
	t.Helper()
	r := authenticatedRequest(t, h, http.MethodGet, endpoint+"?"+query, "", token)
	assertStatus(t, r, 200)
	if r.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("export must not be cached")
	}
	assertJSONKeys(t, r.Body.Bytes(), "export page", []string{"archive_id", "revision", "items", "next_cursor", "has_more"})
	var page exportPage
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&page); err != nil {
		t.Fatal(err)
	}
	if !validID(page.ArchiveID) || !regexp.MustCompile(`^[A-Za-z0-9_-]+$`).MatchString(page.Revision) || page.Items == nil {
		t.Fatalf("invalid archive identity, revision or item list: %#v", page)
	}
	return page
}
