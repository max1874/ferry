package ferry

import (
	"database/sql"
	"io"
	"log"
	"path/filepath"
	"strings"
	"testing"
)

// The tags table as shipped with the nine-color CHECK.
const legacyTagsTable = `CREATE TABLE tags (
    id TEXT NOT NULL PRIMARY KEY CHECK(length(id) = 32 AND id NOT GLOB '*[^0-9a-f]*'),
    name TEXT NOT NULL,
    name_key TEXT NOT NULL,
    color TEXT NOT NULL CHECK(color IN ('gray','red','orange','yellow','green','teal','blue','purple','pink')),
    timeline_id TEXT REFERENCES timelines(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL
);`

func TestTagColorCheckMigration(t *testing.T) {
	a := newLifecycleApp(t)
	dir := t.TempDir()
	// Move the app onto a store in a directory this test can reopen.
	a.store.Close()
	store, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	a.store = store
	a.h = newHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, a.clock.now)
	a.dev = joinTestDevice(t, a.h, "Migration Mac")
	base := scopeBase(defaultTimelineID)
	work := a.createTag(`{"name":"Work","color":"teal","scope":"all"}`)
	local := a.createTag(localTagBody("Inbox", "pink", defaultTimelineID))
	m := a.send(base, `{"text":"tagged"}`)
	a.tag(base, []string{m.ID}, []string{work.ID, local.ID}, nil)
	store.Close()

	// Put the old CHECK back exactly as an existing server has it.
	db, err := sql.Open("sqlite", filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.Exec(`PRAGMA foreign_keys = OFF; BEGIN;
ALTER TABLE tags RENAME TO current_tags;
DROP INDEX tags_name;` + legacyTagsTable + `
INSERT INTO tags SELECT id, name, name_key, color, timeline_id, created_at FROM current_tags;
DROP TABLE current_tags;
CREATE UNIQUE INDEX tags_name ON tags(COALESCE(timeline_id, ''), name_key);
COMMIT;`); err != nil {
		t.Fatal(err)
	}
	var legacy string
	if err := db.QueryRow(`SELECT sql FROM sqlite_schema WHERE name='tags'`).Scan(&legacy); err != nil || !strings.Contains(legacy, "CHECK(color IN (") {
		t.Fatalf("fixture schema %q %v", legacy, err)
	}
	if _, err := db.Exec(`INSERT INTO tags VALUES ('` + strings.Repeat("d", 32) + `','X','x','magenta',NULL,'2026-11-01T00:00:00Z')`); err == nil {
		t.Fatal("the legacy fixture admits a new color")
	}
	db.Close()

	var fresh string
	for round := range 2 { // The second open finds nothing to migrate.
		store, err := OpenStore(t.Context(), dir)
		if err != nil {
			t.Fatal(round, err)
		}
		a.store = store
		a.h = newHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)}, a.clock.now)
		if got := a.catalogTag(work.ID); got.Name != "Work" || got.Color != "teal" || got.Count != 1 {
			t.Fatalf("round %d: shared tag %+v", round, got)
		}
		if round == 0 {
			if got := a.catalogTag(local.ID); got.Color != "pink" || got.TimelineID != defaultTimelineID || got.Count != 1 {
				t.Fatalf("local tag %+v", got)
			}
		} else if got := a.catalogTag(fresh); got.Color != "magenta" {
			t.Fatalf("new-color tag after reopening %+v", got)
		}
		var schema string
		var indexes, triggers int
		if err := store.db.QueryRow(`SELECT sql FROM sqlite_schema WHERE name='tags'`).Scan(&schema); err != nil || strings.Contains(schema, "color IN") {
			t.Fatalf("round %d: tags schema %q %v", round, schema, err)
		}
		if err := store.db.QueryRow(`SELECT
 (SELECT COUNT(*) FROM sqlite_schema WHERE type='index' AND name IN ('tags_name','message_tags_tag')),
 (SELECT COUNT(*) FROM sqlite_schema WHERE type='trigger' AND name IN ('tag_recall_intent','tag_timeline_removed','tag_state_cursor')),
 (SELECT COUNT(*) FROM sqlite_schema WHERE name LIKE 'legacy_%tags')`).Scan(&indexes, &triggers, new(int)); err != nil || indexes != 2 || triggers != 3 {
			t.Fatalf("round %d: indexes %d triggers %d %v", round, indexes, triggers, err)
		}
		var fkRef string
		if err := store.db.QueryRow(`SELECT "table" FROM pragma_foreign_key_list('message_tags') WHERE "from"='tag_id'`).Scan(&fkRef); err != nil || fkRef != "tags" {
			t.Fatalf("round %d: message_tags references %q %v", round, fkRef, err)
		}
		if round == 0 {
			created := a.createTag(`{"name":"Fresh","color":"magenta","scope":"all"}`)
			if created.Color != "magenta" {
				t.Fatalf("new color %+v", created)
			}
			fresh = created.ID
			w := a.call("POST", tagsPath, `{"name":"Nope","color":"black","scope":"all"}`, 400)
			if !strings.Contains(w.Body.String(), "unknown tag color") {
				t.Fatalf("unknown color reply %s", w.Body.String())
			}
			// The cascade still works on the rebuilt tables.
			if _, err := store.deleteTag(t.Context(), a.dev.Device.ID, local.ID, a.catalog().Revision); err != nil {
				t.Fatal(err)
			}
			var left int
			if err := store.db.QueryRow(`SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, local.ID).Scan(&left); err != nil || left != 0 {
				t.Fatalf("assignments of a deleted tag: %d %v", left, err)
			}
		}
		store.Close()
	}
}
