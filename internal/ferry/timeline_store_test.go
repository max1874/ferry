package ferry

import (
	"context"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func addSyntheticRoom(t *testing.T, s *Store, name string) context.Context {
	t.Helper()
	id, err := newID()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`INSERT INTO timelines(id,name) VALUES (?,?)`, id, name); err != nil {
		t.Fatal(err)
	}
	return withTimeline(t.Context(), id)
}

func syntheticDevice(t *testing.T, s *Store) Device {
	t.Helper()
	d, err := s.CreateDevice(t.Context(), "Test Mac", [32]byte{})
	if err != nil {
		t.Fatal(err)
	}
	return d
}

func TestTimelineStoreIsolation(t *testing.T) {
	s := openTestStore(t)
	dev := syntheticDevice(t, s)
	rooms := []context.Context{t.Context(), addSyntheticRoom(t, s, "Notes"), addSyntheticRoom(t, s, "Inbox")}
	const link = "https://example.test/target"
	var texts, files, recalled []Message
	for _, ctx := range rooms {
		m, err := s.CreateTextForDevice(ctx, dev, link)
		if err != nil {
			t.Fatal(err)
		}
		m, err = s.EditText(ctx, dev.ID, m.ID, "edited "+link, 0)
		if err != nil {
			t.Fatal(err)
		}
		texts = append(texts, m)
		f, err := s.CreateFile(ctx, "Web", "target.txt", "text/plain", strings.NewReader(timelineID(ctx)))
		if err != nil {
			t.Fatal(err)
		}
		files = append(files, f)
		if _, err = s.setFavorite(ctx, dev.ID, f.ID, true); err != nil {
			t.Fatal(err)
		}
		gone, err := s.CreateText(ctx, "Web", "remove this")
		if err != nil {
			t.Fatal(err)
		}
		if err := s.RetractMessage(ctx, dev.ID, gone.ID); err != nil {
			t.Fatal(err)
		}
		recalled = append(recalled, gone)
	}
	for i, ctx := range rooms {
		t.Run(timelineID(ctx), func(t *testing.T) {
			for j := range rooms {
				if i == j {
					continue
				}
				// Include a matching URL and real edit version; neither possession
				// of an ID nor of its metadata grants access through another room.
				if err := s.checkPreviewLink(ctx, dev.ID, texts[j].ID, link); !errors.Is(err, ErrNotFound) {
					t.Fatalf("foreign link: %v", err)
				}
				if _, err := s.EditText(ctx, dev.ID, texts[j].ID, "wrong room", texts[j].EditSequence); !errors.Is(err, ErrNotFound) {
					t.Fatalf("foreign edit: %v", err)
				}
				if _, err := s.setFavorite(ctx, dev.ID, files[j].ID, false); !errors.Is(err, ErrNotFound) {
					t.Fatalf("foreign favorite: %v", err)
				}
				for _, m := range []Message{files[j], recalled[j]} {
					if err := s.RetractMessage(ctx, dev.ID, m.ID); !errors.Is(err, ErrNotFound) {
						t.Fatalf("foreign recall or retry: %v", err)
					}
				}
				if _, f, err := s.OpenFile(ctx, files[j].ID); !errors.Is(err, ErrNotFound) || f != nil {
					t.Fatalf("foreign open: %v %v", f, err)
				}
			}
			msgs, cursor, err := s.ListMessages(ctx, 0, 10)
			if err != nil || len(msgs) != 2 || msgs[0].ID != texts[i].ID || msgs[1].ID != files[i].ID || cursor != files[i].Sequence {
				t.Fatalf("poll: %v, %d, %v", msgs, cursor, err)
			}
			edits, ec, err := s.ListEdits(ctx, 0, 10)
			if err != nil || len(edits) != 1 || edits[0].ID != texts[i].ID || ec != texts[i].EditSequence {
				t.Fatalf("edit feed: %v, %d, %v", edits, ec, err)
			}
			changes, fc, err := s.favoriteChanges(ctx, 0, 10)
			if err != nil || len(changes) != 1 || changes[0].ID != files[i].ID || !changes[0].Favorite || fc != changes[0].Sequence {
				t.Fatalf("stars: %v, %d, %v", changes, fc, err)
			}
			gone, _, err := s.ListRetractions(ctx, 0, 10)
			if err != nil || !slices.Equal(gone, []string{recalled[i].ID}) {
				t.Fatalf("recall feed: %v %v", gone, err)
			}
			for pageNum, before := range []int64{0, files[i].Sequence} {
				page, err := s.search(ctx, searchQuery{kind: "all", text: "target", before: before, limit: 1})
				wantID := []string{files[i].ID, texts[i].ID}[pageNum]
				if err != nil || len(page.Messages) != 1 || page.Messages[0].ID != wantID || page.HasMore != (pageNum == 0) {
					t.Fatalf("search page %d: %#v %v", pageNum, page, err)
				}
			}
			if err := s.checkPreviewLink(ctx, dev.ID, texts[i].ID, link); err != nil {
				t.Fatal(err)
			}
			_, f, err := s.OpenFile(ctx, files[i].ID)
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			b, err := io.ReadAll(f)
			if err != nil || string(b) != timelineID(ctx) {
				t.Fatalf("wrong bytes: %q %v", b, err)
			}
		})
	}
}

func TestTimelineFileOwnershipAndSourcePath(t *testing.T) {
	s := openTestStore(t)
	ctx := addSyntheticRoom(t, s, "Files")
	file, err := s.CreateFile(ctx, "Web", "local.txt", "text/plain", strings.NewReader("one"))
	if err != nil {
		t.Fatal(err)
	}
	foreign, err := s.CreateFile(t.Context(), "Web", "foreign.txt", "text/plain", strings.NewReader("two"))
	if err != nil {
		t.Fatal(err)
	}
	for _, q := range []string{
		`UPDATE messages SET timeline_id='default' WHERE id=?`,
		`INSERT INTO retractions(message_id,timeline_id) VALUES (?,'default')`,
		`DELETE FROM timelines WHERE id=(SELECT timeline_id FROM messages WHERE id=?)`,
	} {
		if _, err := s.db.Exec(q, file.ID); err == nil {
			t.Fatalf("database permitted inconsistent ownership: %s", q)
		}
	}
	// Even a same-length foreign blob must not be served through a substituted link.
	path := filepath.Join(s.blobsDir, file.ID+".blob")
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(foreign.ID+".blob", path); err != nil {
		t.Fatal(err)
	}
	if _, f, err := s.OpenFile(ctx, file.ID); err == nil || f != nil {
		t.Fatal("opened a substituted source")
	}
}

func TestTimelineRevisionBelongsToChangedScope(t *testing.T) {
	s := openTestStore(t)
	ctx := addSyntheticRoom(t, s, "Changing")
	dev := syntheticDevice(t, s)
	revision := func(ctx context.Context) string {
		t.Helper()
		var rev string
		if err := s.db.QueryRow(`SELECT revision FROM timelines WHERE id=?`, timelineID(ctx)).Scan(&rev); err != nil || !validID(rev) {
			t.Fatalf("bad revision: %s %v", rev, err)
		}
		return rev
	}
	baseline, last := revision(t.Context()), revision(ctx)
	check := func(changed bool) {
		t.Helper()
		next := revision(ctx)
		if baseline != revision(t.Context()) || changed != (last != next) {
			t.Fatalf("wrong invalidation: changed=%t, old=%q new=%q", changed, last, next)
		}
		last = next
	}
	m, err := s.CreateText(ctx, "Legacy", "fix me")
	if err != nil {
		t.Fatal(err)
	}
	check(true)
	if _, err := s.EditText(ctx, dev.ID, m.ID, "edited", 0); err != nil {
		t.Fatal(err)
	}
	check(true)
	for i, value := range []bool{true, true, false} {
		if _, err := s.setFavorite(ctx, dev.ID, m.ID, value); err != nil {
			t.Fatal(err)
		}
		check(i != 1)
	}
	for i := range 2 {
		if err := s.RetractMessage(ctx, dev.ID, m.ID); err != nil {
			t.Fatal(err)
		}
		check(i == 0)
	}
}

func TestTimelineStorageRejectsStaleScopeAtInsert(t *testing.T) {
	s := openTestStore(t)
	ctx := addSyntheticRoom(t, s, "Removed")
	dev := syntheticDevice(t, s)
	if _, err := s.db.Exec(`DELETE FROM timelines WHERE id=?`, timelineID(ctx)); err != nil {
		t.Fatal(err)
	}
	for _, stale := range []context.Context{ctx, withTimeline(t.Context(), "")} {
		if _, err := s.CreateText(stale, "CLI", "late"); !errors.Is(err, ErrTimelineNotFound) {
			t.Fatalf("stale CLI write: %v", err)
		}
		if _, err := s.CreateTextForDevice(stale, dev, "late"); !errors.Is(err, ErrTimelineNotFound) {
			t.Fatalf("stale device write: %v", err)
		}
		if _, err := s.CreateFileForDevice(stale, dev, "late.txt", "text/plain", strings.NewReader("late")); !errors.Is(err, ErrTimelineNotFound) {
			t.Fatalf("stale upload: %v", err)
		}
		if _, err := s.db.Exec(`INSERT INTO messages(id,kind,sender_name,text_body,created_at,timeline_id) VALUES(?,'text','CLI','orphan','2026-01-01T00:00:00Z',?)`, oldMessageID, timelineID(stale)); err == nil {
			t.Fatal("database accepted orphan message")
		}
		if _, err := s.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES(?,?)`, oldMessageID, timelineID(stale)); err == nil {
			t.Fatal("database accepted orphan intent")
		}
	}
	entries, err := os.ReadDir(s.blobsDir)
	if err != nil || len(entries) != 0 {
		t.Fatalf("orphan blob after rejected upload: %v %v", entries, err)
	}
	var timelineCount, messageCount int
	if err := s.db.QueryRow(`SELECT (SELECT COUNT(*) FROM timelines),(SELECT COUNT(*) FROM messages)`).Scan(&timelineCount, &messageCount); err != nil || timelineCount != 1 || messageCount != 0 {
		t.Fatalf("resurrected room or leaked to default: %d %d %v", timelineCount, messageCount, err)
	}
}
