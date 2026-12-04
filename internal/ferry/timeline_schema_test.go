package ferry

import (
	"database/sql"
	"io"
	"os"
	"path/filepath"
	"testing"
)

const (
	oldMessageID = "11111111111111111111111111111111"
	oldFileID    = "22222222222222222222222222222222"
	oldRecallID  = "33333333333333333333333333333333"
	oldArchiveID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
	oldRevision  = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
)

// Build a synthetic pre-timeline DB directly, including the singleton triggers
// that shipped. Using OpenStore to build the fixture would test only new DBs.
func seedSingletonArchive(t *testing.T, dir string, extraDDL string) {
	t.Helper()
	db, err := sql.Open("sqlite", filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	_, err = db.Exec(`
	CREATE TABLE messages (sequence INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE, kind TEXT NOT NULL,
	    sender_name TEXT NOT NULL, text_body TEXT, file_name TEXT, media_type TEXT, file_size INTEGER, blob_name TEXT UNIQUE, created_at TEXT NOT NULL);
	CREATE TABLE message_edits (sequence INTEGER PRIMARY KEY AUTOINCREMENT, message_id TEXT NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE, edited_by TEXT NOT NULL);
	CREATE TABLE message_favorites (sequence INTEGER PRIMARY KEY AUTOINCREMENT, message_id TEXT NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE, favorite INTEGER NOT NULL);
	CREATE TABLE retractions (message_id TEXT PRIMARY KEY, sequence INTEGER UNIQUE);
	CREATE TABLE export_state (singleton INTEGER PRIMARY KEY CHECK(singleton=1), archive_id TEXT NOT NULL, revision TEXT NOT NULL);
	CREATE TRIGGER export_on_message AFTER INSERT ON messages BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
	CREATE TRIGGER export_on_recall AFTER INSERT ON retractions BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
	CREATE TRIGGER export_on_edit AFTER INSERT ON message_edits BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
	CREATE TRIGGER export_on_favorite AFTER INSERT ON message_favorites BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
	INSERT INTO messages(sequence,id,kind,sender_name,text_body,created_at) VALUES(7,'` + oldMessageID + `','text','Legacy','corrected','2026-01-01T00:00:00Z');
	INSERT INTO messages(sequence,id,kind,sender_name,file_name,media_type,file_size,blob_name,created_at) VALUES(9,'` + oldFileID + `','file','Legacy','old.txt','text/plain',3,'` + oldFileID + `.blob','2026-01-01T00:00:00Z');
	INSERT INTO message_edits VALUES(5,'` + oldMessageID + `','Editor');
	INSERT INTO message_favorites VALUES(6,'` + oldMessageID + `',1);
	INSERT INTO retractions VALUES('` + oldRecallID + `',4);
	INSERT INTO export_state VALUES(1,'` + oldArchiveID + `','` + oldRevision + `');` + extraDDL)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(dir, "blobs"), 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "blobs", oldFileID+".blob"), []byte("old"), 0600); err != nil {
		t.Fatal(err)
	}
}

func TestTimelineMigrateSingletonAndReopen(t *testing.T) {
	dir, ctx := t.TempDir(), t.Context()
	seedSingletonArchive(t, dir, "")
	for range 2 {
		s, err := OpenStore(ctx, dir)
		if err != nil {
			t.Fatal(err)
		}
		t.Cleanup(func() { s.Close() })
		var archive, revision, name string
		if err := s.db.QueryRow(`SELECT archive_id,revision,name FROM timelines WHERE id='default'`).Scan(&archive, &revision, &name); err != nil {
			t.Fatal(err)
		}
		if archive != oldArchiveID || revision != oldRevision || name != "Default" {
			t.Fatalf("changed singleton identity: %s %s %s", archive, revision, name)
		}
		history, err := s.history(ctx, historyQuery{limit: 1, favoritesOnly: true})
		if err != nil || history.HasMore || len(history.Messages) != 1 || history.Messages[0].ID != oldMessageID ||
			len(history.FavoriteChanges) != 1 || history.FavoriteChanges[0] != (favoriteChange{ID: oldMessageID, Favorite: true, Sequence: 6}) ||
			history.historyCursors != (historyCursors{NextCursor: 9, NextEditCursor: 5, NextFavoriteCursor: 6, NextRetractionCursor: 4}) {
			t.Fatalf("migrated history snapshot: %+v %v", history, err)
		}
		messages, cursor, err := s.ListMessages(ctx, 0, 10)
		if err != nil || len(messages) != 2 || cursor != 9 || messages[0].Sequence != 7 || messages[0].ID != oldMessageID || messages[1].ID != oldFileID || messages[0].EditedBy != "Editor" || messages[0].Text == nil || *messages[0].Text != "corrected" {
			t.Fatalf("migrated messages: %#v, %d, %v", messages, cursor, err)
		}
		fileMessage, file, err := s.OpenFile(ctx, oldFileID)
		if err != nil {
			t.Fatal(err)
		}
		if fileMessage.File.DownloadURL != "/api/v1/files/"+oldFileID || fileMessage.File.Name != "old.txt" {
			t.Fatal("changed original file receipt", fileMessage)
		}
		b, err := io.ReadAll(file)
		file.Close()
		if err != nil || string(b) != "old" {
			t.Fatalf("changed original file: %q %v", b, err)
		}
		edits, ec, err := s.ListEdits(ctx, 0, 10)
		if err != nil || ec != 5 || len(edits) != 1 || edits[0].ID != oldMessageID {
			t.Fatalf("edits: %v %d %v", edits, ec, err)
		}
		stars, fc, err := s.favoriteChanges(ctx, 0, 10)
		if err != nil || fc != 6 || len(stars) != 1 || stars[0].ID != oldMessageID || !stars[0].Favorite {
			t.Fatalf("favorites: %v %d %v", stars, fc, err)
		}
		gone, rc, err := s.ListRetractions(ctx, 0, 10)
		if err != nil || rc != 4 || len(gone) != 1 || gone[0] != oldRecallID {
			t.Fatalf("recalls: %v %d %v", gone, rc, err)
		}
		if err := s.Close(); err != nil {
			t.Fatal(err)
		}
	}
}

func TestTimelineMigrationFailureIsAtomic(t *testing.T) {
	dir := t.TempDir()
	seedSingletonArchive(t, dir, `CREATE TABLE messages_timeline_sequence(unexpected TEXT);`)
	if s, err := OpenStore(t.Context(), dir); err == nil {
		s.Close()
		t.Fatal("migration ignored an index name conflict")
	}
	db, err := sql.Open("sqlite", filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var archive, revision string
	var newObjects, oldTriggers int
	err = db.QueryRow(`SELECT archive_id, revision,
		(SELECT COUNT(*) FROM sqlite_schema WHERE name='timelines') + (SELECT COUNT(*) FROM pragma_table_info('messages') WHERE name='timeline_id'),
		(SELECT COUNT(*) FROM sqlite_schema WHERE type='trigger' AND name LIKE 'export_on_%') FROM export_state WHERE singleton=1`).Scan(&archive, &revision, &newObjects, &oldTriggers)
	if err != nil || newObjects != 0 || oldTriggers != 4 || archive != oldArchiveID || revision != oldRevision {
		t.Fatalf("partial migration: %q %q new=%d triggers=%d err=%v", archive, revision, newObjects, oldTriggers, err)
	}
}
