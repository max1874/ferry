package ferry

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"io"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

const (
	groupZIPLinkPath = "/api/v1/export/group-zip-link"
	clientBatchKey   = "1234567890abcdef1234567890abcdef"
)

func groupBody(t *testing.T, batch string, ids ...string) string {
	t.Helper()
	b, err := json.Marshal(map[string]any{"batch_id": batch, "message_ids": ids})
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}

func addBatchFile(t *testing.T, d *downloadTest, sender Device, name, body string) Message {
	t.Helper()
	m, err := d.store.createBatchFileForDevice(t.Context(), sender, name, "application/octet-stream", clientBatchKey, strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	return m
}

func TestGroupZIPExactSelection(t *testing.T) {
	d := newDownloadTest(t, "unrelated legacy file bytes")
	if _, err := d.store.CreateText(t.Context(), "Peer", "unrelated transcript text"); err != nil {
		t.Fatal(err)
	}
	// Cross page boundaries; same display names, binary originals, zero bytes,
	// and a hidden sibling among matches. One reader saves a different sender's files.
	var ids, names, bodies []string
	var batch, hiddenID string
	for i := range maxGroupZIPIDs {
		name, suffix, body := "相片 1.jpg", "相片 1.jpg", fmt.Sprintf("\x00\xff%04d", i)
		if i == zipFilePage {
			hiddenID = addBatchFile(t, d, d.owner.Device, "hidden-sibling.bin", "hidden sibling bytes").ID
			name, suffix, body = "../dir/CON:?.txt", "CON__.txt", ""
		}
		m := addBatchFile(t, d, d.owner.Device, name, body)
		batch = m.BatchID
		ids = append(ids, m.ID)
		names = append(names, "files/"+m.ID+"-"+suffix)
		bodies = append(bodies, body)
	}
	slices.Reverse(ids) // presentation/search order cannot redefine ZIP order
	url, expires := postZIPLink(t, d, d.phone.Token, groupZIPLinkPath, groupBody(t, batch, ids...))
	if !expires.Equal(d.now.Add(zipLinkLifetime)) {
		t.Fatal("group ticket uses a different admission window")
	}
	w := authenticatedRequest(t, d, "GET", url, "", "")
	assertStatus(t, w, 200)
	assertZIPHeaders(t, w.Header(), getExport(t, d, d.phone.Token, "limit=1").ArchiveID)
	z, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len()))
	if err != nil || len(z.File) != len(names) {
		t.Fatalf("incorrect selection: %v", err)
	}
	for i, f := range z.File {
		if f.Name != names[i] || f.Method != zip.Store || f.CompressedSize64 != uint64(len(bodies[i])) {
			t.Fatalf("wrong entry at %d: %+v", i, f.FileHeader)
		}
		r, err := f.Open()
		if err != nil {
			t.Fatal(err)
		}
		b, err := io.ReadAll(r)
		r.Close()
		if err != nil || string(b) != bodies[i] {
			t.Fatalf("wrong original at %d: %v", i, err)
		}
	}
	for _, absent := range []string{"conversation.txt", "unrelated transcript text", d.file.ID, "unrelated legacy file bytes", hiddenID, "hidden-sibling.bin", "hidden sibling bytes", batch, d.phone.Token, d.owner.Device.ID} {
		if bytes.Contains(w.Body.Bytes(), []byte(absent)) {
			t.Fatal("unrelated data in ZIP bytes")
		}
	}
}

func TestGroupZIPAdmission(t *testing.T) {
	d := newDownloadTest(t, "single send")
	m := addBatchFile(t, d, d.owner.Device, "a.txt", "a")
	other := addBatchFile(t, d, d.phone.Device, "a.txt", "not the same explicit send")
	text, err := d.store.CreateText(t.Context(), "author", "not a file")
	if err != nil {
		t.Fatal(err)
	}
	valid := groupBody(t, m.BatchID, m.ID)
	post := func(body string) *httptest.ResponseRecorder {
		return authenticatedRequest(t, d, "POST", groupZIPLinkPath, body, d.phone.Token)
	}
	assertStatus(t, authenticatedRequest(t, d, "POST", groupZIPLinkPath, valid, ""), 401)
	badRequest := func(mediaType, origin string, status int) {
		t.Helper()
		r := httptest.NewRequest("POST", "http://localhost"+groupZIPLinkPath, strings.NewReader(valid))
		r.Header.Set("Authorization", "Bearer "+d.phone.Token)
		r.Header.Set("Content-Type", mediaType)
		r.Header.Set("Origin", origin)
		w := httptest.NewRecorder()
		d.ServeHTTP(w, r)
		assertStatus(t, w, status)
	}
	badRequest("text/plain", "http://localhost", 415)
	badRequest("application/json", "http://other.invalid", 403)
	for _, body := range []string{
		"null", "{}", valid + "{}", groupBody(t, "", m.ID), groupBody(t, strings.Repeat("A", 32), m.ID),
		groupBody(t, m.BatchID, "bad"), groupBody(t, m.BatchID, strings.Repeat("A", 32)),
		groupBody(t, m.BatchID, m.ID, m.ID), groupBody(t, m.BatchID),
		strings.Replace(valid, `["`+m.ID+`"]`, "[]", 1),
		strings.Replace(valid, `"message_ids":`, `"message_ids":[],"message_ids":`, 1),
		strings.Replace(valid, `{`, `{"all":true,`, 1),
	} {
		w := post(body)
		assertStatus(t, w, 400)
		if errorCode(t, w) != "invalid_request" {
			t.Fatal("wrong shape error")
		}
	}
	for _, body := range []string{strings.Repeat(" ", maxGroupZIPBody) + valid, groupBody(t, m.BatchID, make([]string, maxGroupZIPIDs+1)...)} {
		assertStatus(t, post(body), 413)
	}
	gone := addBatchFile(t, d, d.owner.Device, "gone.bin", "pending recall")
	if _, err := d.store.db.Exec(`INSERT INTO retractions(message_id) VALUES(?)`, gone.ID); err != nil {
		t.Fatal(err)
	}
	missing := post(groupBody(t, m.BatchID, strings.Repeat("0", 32)))
	assertStatus(t, missing, 404)
	for _, body := range []string{
		groupBody(t, clientBatchKey, m.ID), groupBody(t, m.BatchID, m.ID, other.ID),
		groupBody(t, m.BatchID, m.ID, text.ID), groupBody(t, m.BatchID, m.ID, gone.ID),
		groupBody(t, m.BatchID, m.ID, d.file.ID),
	} {
		w := post(body)
		assertStatus(t, w, 404)
		if w.Body.String() != missing.Body.String() || w.Header().Get("Cache-Control") != "no-store" {
			t.Fatal("membership error exposed details or was cacheable")
		}
	}

	// The only visible original may be one member. It is still a scoped ZIP.
	u, _ := postZIPLink(t, d, d.phone.Token, groupZIPLinkPath, valid)
	assertStatus(t, authenticatedRequest(t, d, "HEAD", u, "", ""), 200)
	assertStatus(t, authenticatedRequest(t, d, "GET", strings.Replace(u, "/export/downloads/", "/downloads/", 1), "", ""), 404)
	for i := 1; i < maxZIPLinks; i++ {
		zipURL(t, d, d.owner.Token)
	}
	assertStatus(t, post(valid), 429)
	d.now = d.now.Add(zipLinkLifetime)
	assertStatus(t, authenticatedRequest(t, d, "GET", u, "", ""), 404)
	u, _ = postZIPLink(t, d, d.phone.Token, groupZIPLinkPath, valid)
	if _, err := d.store.db.Exec(`UPDATE timelines SET archive_id=lower(hex(randomblob(16))) WHERE id='default'`); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, d, "GET", u, "", ""), 404)
	u, _ = postZIPLink(t, d, d.phone.Token, groupZIPLinkPath, valid)
	if err := d.store.RetractMessage(t.Context(), d.owner.Device.ID, m.ID); err != nil {
		t.Fatal(err)
	}
	assertStatus(t, authenticatedRequest(t, d, "GET", u, "", ""), 404)
	assertStatus(t, post(valid), 404)
}

func TestGroupZIPRejectsSiblingFileEvenWithSameBatch(t *testing.T) {
	d := newDownloadTest(t, "default")
	a := newExportTestTimeline(t, d, d.phone.Token, "A")
	ctx := withTimeline(t.Context(), a)
	local, err := d.store.createBatchFileForDevice(ctx, d.owner.Device, "same.txt", "text/plain", clientBatchKey, strings.NewReader("A only"))
	if err != nil {
		t.Fatal(err)
	}
	other := addBatchFile(t, d, d.owner.Device, "same.txt", "default only")
	if local.BatchID != other.BatchID {
		t.Fatal("fixture must share batch ID across timelines")
	}
	endpoint := "/api/v1/timelines/" + a + "/export/group-zip-link"
	for _, path := range []string{endpoint, groupZIPLinkPath} {
		mixed := authenticatedRequest(t, d, "POST", path, groupBody(t, local.BatchID, local.ID, other.ID), d.phone.Token)
		assertStatus(t, mixed, 404)
		if errorCode(t, mixed) != "not_found" {
			t.Fatal("unexpected mixed-selection response")
		}
	}
	url, _ := postZIPLink(t, d, d.phone.Token, endpoint, groupBody(t, local.BatchID, local.ID))
	if err := d.store.RetractMessage(t.Context(), d.phone.Device.ID, other.ID); err != nil {
		t.Fatal(err)
	}
	w := authenticatedRequest(t, d, "GET", url, "", "")
	assertStatus(t, w, 200)
	z, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len()))
	if err != nil || len(z.File) != 1 || z.File[0].Name != "files/"+local.ID+"-same.txt" || z.File[0].CRC32 != crc32.ChecksumIEEE([]byte("A only")) {
		t.Fatalf("wrong scoped group ZIP: %v", err)
	}
	page := getExportAt(t, d, d.phone.Token, "/api/v1/timelines/"+a+"/export", "")
	assertStatus(t, authenticatedRequest(t, d, "POST", "/api/v1/timelines/"+a+"/clear", fmt.Sprintf(`{"confirmation":"Deletar tudo","revision":%q}`, page.Revision), d.phone.Token), 200)
	assertStatus(t, authenticatedRequest(t, d, "GET", url, "", ""), 404)
}

func TestGroupZIPAbortsWithoutSeal(t *testing.T) {
	for _, mode := range []string{"next source missing", "next source recalled", "unrelated favorite", "revoked at seal"} {
		t.Run(mode, func(t *testing.T) {
			d := newDownloadTest(t, "not selected")
			first := addBatchFile(t, d, d.owner.Device, "first", strings.Repeat("data", zipBufferSize))
			const marker = "second selected original"
			last := addBatchFile(t, d, d.owner.Device, "last", marker)
			u, _ := postZIPLink(t, d, d.phone.Token, groupZIPLinkPath, groupBody(t, first.BatchID, last.ID, first.ID))
			w := httptest.NewRecorder()
			hook := &zipTestWriter{ResponseWriter: w}
			hook.afterWrite = func(_ []byte) {
				hook.afterWrite = nil
				var err error
				switch mode {
				case "next source missing":
					err = os.Remove(filepath.Join(d.store.blobsDir, last.ID+".blob"))
				case "next source recalled":
					err = d.store.RetractMessage(t.Context(), d.owner.Device.ID, last.ID)
				case "unrelated favorite":
					_, err = d.store.setFavorite(t.Context(), d.owner.Device.ID, d.file.ID, true)
				}
				if err != nil {
					t.Fatal(err)
				}
			}
			hook.onFlush = func() error {
				if mode != "revoked at seal" {
					t.Fatal("reached final flush after source or revision failure")
				}
				return d.store.DeleteDevice(t.Context(), d.owner.Device.ID, d.phone.Device.ID)
			}
			serveAborted(t, d, hook, httptest.NewRequest("GET", "http://localhost"+u, nil))
			if hook.afterWrite != nil || bytes.Contains(w.Body.Bytes(), []byte(marker)) != (mode == "revoked at seal") {
				t.Fatal("failed to stop before the next original")
			}
			if _, err := zip.NewReader(bytes.NewReader(w.Body.Bytes()), int64(w.Body.Len())); err == nil {
				t.Fatal("sealed after failed group export")
			}
		})
	}
}
