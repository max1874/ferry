package ferry

import (
	"io"
	"log"
	"slices"
	"strings"
	"testing"
)

// The previous schema is the current one without expiry, auto-cleanup and
// tags. Build it by removing exactly those objects from a populated database,
// then upgrade it in place twice.
const removeLifecycleSchema = `
DROP TRIGGER tag_state_cursor;
DROP TRIGGER tag_recall_intent;
DROP TRIGGER tag_timeline_removed;
DROP TABLE message_tag_states;
DROP TABLE message_tags;
DROP TABLE tags;
DROP TABLE tag_catalog;
DROP INDEX messages_live_expiry;
DROP INDEX messages_live_created;
ALTER TABLE messages DROP COLUMN expires_at;
ALTER TABLE timelines DROP COLUMN retention_seconds;
ALTER TABLE timelines DROP COLUMN tag_cursor;`

var lifecycleObjects = []string{"tag_state_cursor", "tag_recall_intent", "tag_timeline_removed", "message_tag_states", "message_tags",
	"tags_name", "tags", "tag_catalog", "messages_live_expiry", "messages_live_created"}

func lifecycleSchemaState(t *testing.T, s *Store) (objects int, columns int) {
	t.Helper()
	marks := strings.Repeat("?,", len(lifecycleObjects)-1) + "?"
	args := make([]any, len(lifecycleObjects))
	for i, name := range lifecycleObjects {
		args[i] = name
	}
	if err := s.db.QueryRow(`SELECT COUNT(*) FROM sqlite_schema WHERE name IN (`+marks+`)`, args...).Scan(&objects); err != nil {
		t.Fatal(err)
	}
	if err := s.db.QueryRow(`SELECT (SELECT COUNT(*) FROM pragma_table_info('messages') WHERE name='expires_at') +
		(SELECT COUNT(*) FROM pragma_table_info('timelines') WHERE name IN ('retention_seconds','tag_cursor'))`).Scan(&columns); err != nil {
		t.Fatal(err)
	}
	return objects, columns
}

func TestLifecycleSchemaUpgradesPreviousDatabaseInPlace(t *testing.T) {
	ctx, dir := t.Context(), t.TempDir()
	store, err := OpenStore(ctx, dir)
	if err != nil {
		t.Fatal(err)
	}
	h := NewHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)})
	owner := joinTestDevice(t, h, "Upgrade Mac")
	named := catalogCreate(t, h, owner.Token, "Archive")
	text, err := store.CreateTextForDevice(ctx, owner.Device, "before upgrade")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.EditText(ctx, owner.Device.ID, text.ID, "edited before upgrade", 0); err != nil {
		t.Fatal(err)
	}
	if _, err := store.setFavorite(ctx, owner.Device.ID, text.ID, true); err != nil {
		t.Fatal(err)
	}
	file := catalogFile(t, store, owner.Device, defaultTimelineID, "old file bytes")
	other, err := store.CreateTextForDevice(withTimeline(ctx, named.ID), owner.Device, "named before upgrade")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(removeLifecycleSchema); err != nil {
		t.Fatal(err)
	}
	if objects, columns := lifecycleSchemaState(t, store); objects != 0 || columns != 0 {
		t.Fatalf("fixture still has %d new objects and %d new columns", objects, columns)
	}
	store.Close()

	for round := range 2 {
		store, err = OpenStore(ctx, dir)
		if err != nil {
			t.Fatalf("upgrade round %d: %v", round, err)
		}
		if objects, columns := lifecycleSchemaState(t, store); objects != len(lifecycleObjects) || columns != 3 {
			t.Fatalf("round %d: %d objects, %d columns", round, objects, columns)
		}
		messages, cursor, err := store.ListMessages(ctx, 0, 10)
		if err != nil || len(messages) != 2 || cursor != file.Sequence || messages[0].ID != text.ID || messages[1].ID != file.ID ||
			*messages[0].Text != "edited before upgrade" || messages[0].EditedBy != owner.Device.Name || messages[0].ExpiresAt != "" || messages[0].Tags != nil {
			t.Fatalf("round %d: Default rows %+v %d %v", round, messages, cursor, err)
		}
		page, err := store.history(ctx, historyQuery{limit: 10, favoritesOnly: true})
		if err != nil || len(page.Messages) != 1 || page.Messages[0].ID != text.ID || page.NextTagCursor != 0 || !validID(page.TagsRevision) {
			t.Fatalf("round %d: favorites %+v %v", round, page, err)
		}
		if named, _, err := store.ListMessages(withTimeline(ctx, named.ID), 0, 10); err != nil || len(named) != 1 || named[0].ID != other.ID {
			t.Fatalf("round %d: named rows %+v %v", round, named, err)
		}
		catalogBlob(t, store, file.ID, "old file bytes")
		catalogDBCount(t, store, 0, `SELECT COUNT(*) FROM timelines WHERE retention_seconds IS NOT NULL OR tag_cursor<>0`)
		if round == 0 {
			store.Close()
		}
	}
	defer store.Close()

	// The upgraded database supports the new behaviour, including its triggers.
	a := &lifecycleApp{t: t, store: store, clock: &lifecycleClock{}, dev: owner}
	a.h = NewHandler(store, HandlerOptions{Logger: log.New(io.Discard, "", 0)})
	tag := a.createTag(`{"name":"After upgrade","color":"orange","scope":"all"}`)
	change := a.tag("/api/v1", []string{text.ID, file.ID}, []string{tag.ID}, nil)
	if !slices.Equal(change[0].Tags, []string{tag.ID}) {
		t.Fatalf("assignment after upgrade: %+v", change)
	}
	a.call("DELETE", "/api/v1/messages/"+text.ID, "", 200)
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, text.ID)
	a.count(1, `SELECT COUNT(*) FROM message_tags WHERE message_id=?`, file.ID)
	a.call("PUT", "/api/v1/timelines/"+named.ID+"/retention", `{"seconds":3600,"expected_seconds":0}`, 200)
	expiring := a.send("/api/v1", `{"text":"expires after upgrade","expires_in":60}`)
	assertExpiry(t, expiring, 60)
	gone := catalogCreate(t, a.h, a.dev.Token, "Gone")
	local := a.createTag(localTagBody("Gone only", "red", gone.ID))
	a.tag(scopeBase(gone.ID), []string{a.send(scopeBase(gone.ID), `{"text":"gone"}`).ID}, []string{local.ID}, nil)
	revision := a.catalog().Revision
	info := catalogGet(t, a.h, a.dev.Token, gone.ID)
	a.call("DELETE", catalogPath+"/"+gone.ID, catalogPhrase("Delete timeline", info.Revision), 200)
	a.count(0, `SELECT COUNT(*) FROM tags WHERE id=?`, local.ID)
	a.count(0, `SELECT COUNT(*) FROM message_tags WHERE tag_id=?`, local.ID)
	if a.catalog().Revision == revision {
		t.Fatal("removing a timeline with local tags kept tags_revision after upgrade")
	}
}

func TestLifecycleSchemaFromSingletonArchive(t *testing.T) {
	dir := t.TempDir()
	seedSingletonArchive(t, dir, "")
	s, err := OpenStore(t.Context(), dir)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	if objects, columns := lifecycleSchemaState(t, s); objects != len(lifecycleObjects) || columns != 3 {
		t.Fatalf("%d objects, %d columns", objects, columns)
	}
	messages, _, err := s.ListMessages(t.Context(), 0, 10)
	if err != nil || len(messages) != 2 || messages[0].ExpiresAt != "" || messages[0].Tags != nil {
		t.Fatalf("legacy rows %+v %v", messages, err)
	}
}
