package main

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

const archiveID = "0123456789abcdef0123456789abcdef"
const mockToken = "fixture-device-only"

type object = map[string]any

func text(n int, body string) object {
	return object{"id": fmt.Sprintf("%032x", n), "sequence": n, "entry": "[UTC] Alice\n" + body + "\n\n"}
}
func fileItem(n, size int) object {
	it := text(n, "")
	id := it["id"].(string)
	path := "files/" + id + "-a_b.bin"
	it["file"] = object{"name": "a b.bin", "path": path, "size": size, "download_url": "/api/v1/files/" + id}
	it["entry"] = "[UTC] Alice\nFile: a b.bin\n" + path + "\n\n"
	return it
}
func manifest(rev string, next int, more bool, items ...object) object {
	if items == nil {
		items = []object{}
	}
	return object{"archive_id": archiveID, "revision": rev, "items": items, "next_cursor": next, "has_more": more}
}
func manifestURL(cursor int, rev string) string {
	s := fmt.Sprintf("/api/v1/export?after=%d&limit=25", cursor)
	if rev != "" {
		s += "&revision=" + rev
	}
	return s
}
func urlOf(it object) string  { return it["file"].(object)["download_url"].(string) }
func pathOf(it object) string { return it["file"].(object)["path"].(string) }

// Script each click independently. Any unexpected request (including a second
// download of the same bytes) fails the test, not just the filesystem checks.
type step struct {
	url      string
	response any
}
type fixture struct {
	t          *testing.T
	dest, root string
	server     *httptest.Server
	steps      chan step
	log        strings.Builder
}

func setup(t *testing.T) *fixture {
	t.Helper()
	t.Setenv("FERRY_DEVICE_TOKEN", mockToken)
	f := &fixture{t: t, dest: t.TempDir(), steps: make(chan step, 32)}
	f.root = filepath.Join(f.dest, "Ferry-"+archiveID)
	f.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case s := <-f.steps:
			if r.Method != "GET" || r.Header.Get("Authorization") != "Bearer "+mockToken || r.URL.RequestURI() != s.url {
				t.Errorf("unexpected request; wanted GET %s with device token", s.url)
				w.WriteHeader(400)
				return
			}
			switch v := s.response.(type) {
			case object:
				json.NewEncoder(w).Encode(v)
			case string:
				// Chunked, so the exporter must measure actual bytes including zero.
				w.(http.Flusher).Flush()
				io.WriteString(w, v)
			case int:
				w.WriteHeader(v)
			case http.HandlerFunc:
				v(w, r)
			default:
				t.Error("bad fixture")
			}
		default:
			t.Error("unexpected extra HTTP request")
			w.WriteHeader(400)
		}
	}))
	t.Cleanup(f.server.Close)
	return f
}
func (f *fixture) click(ok bool, steps ...step) {
	f.t.Helper()
	var last object
	for _, s := range steps {
		f.steps <- s
		if p, isPage := s.response.(object); isPage {
			last = p
		}
	}
	if ok {
		n, rev := last["next_cursor"].(int), last["revision"].(string)
		f.steps <- step{manifestURL(n, rev), manifest(rev, n, false)}
	}
	err := run(f.t.Context(), f.server.URL, f.dest, &f.log)
	if (err == nil) != ok || len(f.steps) != 0 {
		f.t.Fatalf("run: %v, %d unconsumed requests", err, len(f.steps))
	}
}
func contents(t *testing.T, path string) string {
	t.Helper()
	b, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	return string(b)
}
func (f *fixture) checkText(items ...object) {
	f.t.Helper()
	var want strings.Builder
	for _, it := range items {
		want.WriteString(it["entry"].(string))
	}
	if contents(f.t, filepath.Join(f.root, "conversation.txt")) != want.String() {
		f.t.Fatal("transcript not the exact current snapshot")
	}
}
func (f *fixture) checkFile(it object, body string) {
	f.t.Helper()
	if contents(f.t, filepath.Join(f.root, pathOf(it))) != body {
		f.t.Fatal("wrong file bytes")
	}
}
func TestSnapshotsAndInterruptedRetry(t *testing.T) {
	f := setup(t)
	draft, zero, bin, fresh := text(1, "rascunho"), fileItem(3, 0), fileItem(4, 3), fileItem(6, 4)
	first := manifestURL(0, "")
	f.click(true, step{first, manifest("r_1", 3, true, draft, zero)}, step{urlOf(zero), ""},
		step{manifestURL(3, "r_1"), manifest("r_1", 4, false, bin)}, step{urlOf(bin), "\x00\xff!"})
	f.checkText(draft, zero, bin)
	if names, err := filepath.Glob(filepath.Join(f.root, "*.txt")); err != nil || len(names) != 1 {
		t.Fatalf("fresh export: expected only conversation.txt, got %v (%v)", names, err)
	}
	f.checkFile(zero, "")
	f.checkFile(bin, "\x00\xff!")
	if contents(t, filepath.Join(f.root, marker)) != "Ferry export v1\n"+archiveID+"\n" {
		t.Fatal("incorrect shared marker")
	}
	f.click(true, step{first, manifest("r_1", 4, false, draft, zero, bin)})
	edited := text(1, "  corrigido\r\n更正  ")
	page1 := step{first, manifest("r_2", 6, true, edited, bin, fresh)}
	last := manifestURL(6, "r_2")
	for _, wrong := range []string{"abc", "abcde"} {
		f.click(false, page1, step{urlOf(fresh), wrong})
		f.checkText(draft, zero, bin)
		if _, err := os.Stat(filepath.Join(f.root, pathOf(fresh))); !errors.Is(err, os.ErrNotExist) {
			t.Fatal("published an incomplete file")
		}
	}
	f.click(false, page1, step{urlOf(fresh), "1234"}, step{last, 409})
	f.checkText(draft, zero, bin)
	f.checkFile(fresh, "1234")
	f.click(false, page1, step{last, manifest("changed", 7, false, text(7, "mixed"))})
	f.checkText(draft, zero, bin)
	f.click(true, step{first, manifest("new", 6, false, edited, bin, fresh)})
	f.checkText(edited, bin, fresh)
	f.checkFile(zero, "")
	f.click(true, step{first, manifest("empty", 0, false)})
	f.checkText()
	f.checkFile(bin, "\x00\xff!")
	f.checkFile(fresh, "1234")
	if strings.Contains(f.log.String(), mockToken) {
		t.Fatal("credential in progress")
	}
}

func TestLegacyTranscriptReceiptIsNotTransferred(t *testing.T) {
	const oldName = "conversa.txt"
	const before, after = "old snapshot", "interrupted replacement"
	hash := func(s string) string { return fmt.Sprintf("%x", sha256.Sum256([]byte(s))) }
	for _, tc := range []struct{ name, priorHash, legacyBytes, userBytes string }{
		{"completed", "", after, after},
		{"pending before rename", hash(before), before, before},
		{"pending after rename", hash(before), after, after},
		{"user edited legacy transcript", "", "my old notes", after},
	} {
		t.Run(tc.name, func(t *testing.T) {
			f := setup(t)
			it := fileItem(1, 5)
			m := step{manifestURL(0, ""), manifest("current", 1, false, it)}
			r, err := openArchive(f.dest, archiveID)
			if err != nil {
				t.Fatal(err)
			}
			defer r.Close()
			if err := r.Mkdir("files", 0700); err != nil {
				t.Fatal(err)
			}
			// Seed the old on-disk format, not receipts generated by the new writer.
			legacyReceipt := oldName + "\n" + tc.priorHash + "\n" + hash(after)
			for path, value := range map[string]string{
				oldName: tc.legacyBytes, state + "transcript": legacyReceipt,
				pathOf(it): "saved", state + it["id"].(string): pathOf(it) + "\n\n" + hash("saved"),
				"conversation.txt": tc.userBytes,
			} {
				if err := put(r, path, []byte(value)); err != nil {
					t.Fatal(err)
				}
			}
			// Even matching a hash in the old receipt doesn't authorize a new path.
			f.click(false, m)
			if err := r.Rename("conversation.txt", "user-notes.txt"); err != nil {
				t.Fatal(err)
			}
			f.click(true, m) // no attachment GET is scripted: reuse the saved copy
			f.checkText(it)
			if contents(t, filepath.Join(f.root, oldName)) != tc.legacyBytes ||
				contents(t, filepath.Join(f.root, state, "transcript")) != legacyReceipt ||
				contents(t, filepath.Join(f.root, "user-notes.txt")) != tc.userBytes {
				t.Fatal("export changed the legacy snapshot, its receipt, or the user's file")
			}
			f.checkFile(it, "saved")
		})
	}
}

func TestFenceAfterLastAttachment(t *testing.T) {
	f := setup(t)
	old, edited, it := text(1, "old"), text(1, "edited"), fileItem(2, 1)
	first := manifestURL(0, "")
	f.click(true, step{first, manifest("old", 1, false, old)})
	m := step{first, manifest("new", 2, false, edited, it)}
	last := manifestURL(2, "new")
	f.click(false, m, step{urlOf(it), "x"}, step{last, 409})
	f.checkFile(it, "x")
	f.checkText(old)
	other := manifest("new", 2, false)
	other["archive_id"] = strings.Repeat("a", 32)
	for _, bad := range []any{401, other, manifest("changed", 2, false), manifest("new", 3, false, text(3, "extra"))} {
		f.click(false, m, step{last, bad})
		f.checkText(old)
	}
	f.click(true, m)
	f.checkText(edited, it)
}

func TestRejectUnownedAndChangedFilesBeforeDownload(t *testing.T) {
	f := setup(t)
	it := fileItem(1, 2)
	m := step{manifestURL(0, ""), manifest("r", 1, false, it)}
	must := func(err error) {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
	}
	must(os.MkdirAll(filepath.Join(f.root, "files"), 0700))
	name := filepath.Join(f.root, pathOf(it))
	must(os.WriteFile(name, []byte("xx"), 0600))
	f.click(false, m)
	if _, err := os.Stat(filepath.Join(f.root, marker)); !errors.Is(err, os.ErrNotExist) {
		t.Fatal("claimed unrelated folder")
	}
	must(os.WriteFile(filepath.Join(f.root, marker), []byte("wrong\n"), 0600))
	f.click(false, m)
	must(os.WriteFile(filepath.Join(f.root, marker), []byte("Ferry export v1\n"+archiveID+"\n"), 0600))
	f.click(false, m)
	if contents(t, name) != "xx" {
		t.Fatal("overwrote unowned file")
	}
	must(os.Remove(name))
	f.click(true, m, step{urlOf(it), "ok"})
	must(os.WriteFile(name, []byte("xx"), 0600))
	f.click(false, m)
	must(os.WriteFile(name, []byte("ok"), 0600))
	must(os.WriteFile(filepath.Join(f.root, transcript), []byte("my notes"), 0600))
	f.click(false, m)
	if contents(t, filepath.Join(f.root, transcript)) != "my notes" {
		t.Fatal("changed user transcript")
	}
}

func TestCollisionDuringDownload(t *testing.T) {
	f := setup(t)
	it := fileItem(1, 0)
	m := step{manifestURL(0, ""), manifest("r", 1, false, it)}
	f.click(false, m, step{urlOf(it), http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		// The name was free at preflight but the user claimed it in flight.
		if err := os.WriteFile(filepath.Join(f.root, pathOf(it)), nil, 0600); err != nil {
			t.Error(err)
		}
	})})
	f.click(false, m) // neither fetch again nor adopt the unrelated empty file
	f.checkFile(it, "")
}

func TestMaliciousManifest(t *testing.T) {
	f := setup(t)
	for _, mutate := range []func(object, object){
		func(p, it object) { p["archive_id"] = "../elsewhere" }, func(p, it object) { p["next_cursor"] = 9 }, func(p, it object) { p["revision"] = "r?a=1" },
		func(p, it object) { it["id"] = "../../file" }, func(p, it object) { it["file"].(object)["path"] = "../outside" },
		func(p, it object) { it["file"].(object)["path"] = "files/" + it["id"].(string) + "-../evil" },
		func(p, it object) { it["file"].(object)["path"] = "files/" + it["id"].(string) + "-x:secret" },
		func(p, it object) { it["file"].(object)["download_url"] = "//other/token" }, func(p, it object) { delete(it["file"].(object), "size") },
	} {
		it := fileItem(1, 0)
		p := manifest("r", 1, false, it)
		mutate(p, it)
		f.click(false, step{manifestURL(0, ""), p})
	}
	names, err := os.ReadDir(f.dest)
	if err != nil || len(names) != 0 {
		t.Fatal("invalid manifest touched archive")
	}
}

func TestLockAndCancellation(t *testing.T) {
	f := setup(t)
	it := fileItem(1, 3)
	started := make(chan struct{})
	m := step{manifestURL(0, ""), manifest("r", 1, false, it)}
	f.steps <- m
	f.steps <- step{urlOf(it), http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.(http.Flusher).Flush()
		close(started)
		<-r.Context().Done()
	})}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- run(ctx, f.server.URL, f.dest, io.Discard) }()
	select {
	case <-started:
	case err := <-done:
		t.Fatal(err)
	}
	f.click(false, m) // no second file request while the first writer is active
	cancel()
	if err := <-done; err == nil {
		t.Fatal("cancelled export succeeded")
	}
	f.click(true, m, step{urlOf(it), "abc"})
	f.checkFile(it, "abc")
}

func TestRejectSymlinkedFileDirectory(t *testing.T) {
	f := setup(t)
	m := step{manifestURL(0, ""), manifest("r", 0, false)}
	f.click(true, m)
	out := t.TempDir()
	if err := os.Remove(filepath.Join(f.root, "files")); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(out, filepath.Join(f.root, "files")); err != nil {
		t.Fatal(err)
	}
	f.click(false, m)
	entries, err := os.ReadDir(out)
	if err != nil || len(entries) != 0 {
		t.Fatal("followed symlink")
	}
}
