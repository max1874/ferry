package ferry

import (
	"fmt"
	"net/url"
	"strings"
	"testing"
)

func TestExportManifestRevisionAndOriginalPaths(t *testing.T) {
	h, s := newRawTestApp(t, false)
	d := joinTestDevice(t, h, "Author")
	ctx := t.Context()
	text, err := s.CreateTextForDevice(ctx, d.Device, "  original\r\n文字  ")
	if err != nil {
		t.Fatal(err)
	}
	file, err := s.CreateFileForDevice(ctx, d.Device, "../CON:?.txt", "text/plain", strings.NewReader("original bytes"))
	if err != nil {
		t.Fatal(err)
	}
	get := func(q string) exportPage {
		t.Helper()
		r := authenticatedRequest(t, h, "GET", "/api/v1/export?"+q, "", d.Token)
		assertStatus(t, r, 200)
		var p exportPage
		decodeResponse(t, r, &p)
		return p
	}
	first := get("limit=1")
	if len(first.Items) != 1 || first.Items[0].ID != text.ID || !strings.Contains(first.Items[0].Entry, *text.Text) || !first.HasMore || !validID(first.ArchiveID) {
		t.Fatal(first)
	}
	next := get(fmt.Sprintf("after=%d&limit=1&revision=%s", first.NextCursor, url.QueryEscape(first.Revision)))
	if len(next.Items) != 1 || next.Items[0].ID != file.ID || next.Items[0].File.Path != "files/"+file.ID+"-CON__.txt" || next.Items[0].File.Size != int64(len("original bytes")) || next.Items[0].File.MediaType != "text/plain" || next.HasMore {
		t.Fatal(next)
	}
	if _, err = s.setFavorite(ctx, d.Device.ID, text.ID, true); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/export?revision="+first.Revision, "", d.Token), 409)
	starred := get("")
	if !strings.Contains(starred.Items[0].Entry, "[★]") {
		t.Fatal("star absent")
	}
	if _, err = s.setFavorite(ctx, d.Device.ID, text.ID, true); err != nil {
		t.Fatal(err)
	}
	if p := get("revision=" + starred.Revision); p.Revision != starred.Revision {
		t.Fatal("idempotent star changed revision")
	}
	if _, err = s.EditText(ctx, d.Device.ID, text.ID, "corrected", 0); err != nil {
		t.Fatal(err)
	}
	if p := get(""); !strings.Contains(p.Items[0].Entry, "corrected") || strings.Contains(p.Items[0].Entry, "original") {
		t.Fatal("stale export")
	}
	if _, err = s.db.Exec(`INSERT INTO retractions(message_id) VALUES(?)`, file.ID); err != nil {
		t.Fatal(err)
	}
	if p := get(""); len(p.Items) != 1 {
		t.Fatal("pending delete exported")
	}
	for _, q := range []string{"limit=0", "limit=201", "after=-1", "revision=", "q=x", "limit=1&limit=2"} {
		assertStatus(t, authenticatedRequest(t, h, "GET", "/api/v1/export?"+q, "", d.Token), 400)
	}
}
