package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
)

// The palette (tagColors) is validated in Go only, so it can grow without a
// migration. Until 2026-11 the tags table pinned the nine first colors in a
// CHECK; migrateTags rebuilds such a table once.
//
// A tag is global (timeline_id NULL) or local to one timeline, and is gone
// with that timeline. Assignments and their change stream are per message.
// message_tag_states keeps only the last change per message, like
// message_favorites. Unlike favorites, a recall intent removes both the
// assignments and the state at once: no reader may see a recalled message
// through a tag, even before its row is purged.
const tagsSchema = `
CREATE TABLE IF NOT EXISTS tag_catalog (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    revision TEXT NOT NULL CHECK(length(revision) = 32 AND revision NOT GLOB '*[^0-9a-f]*')
);
INSERT INTO tag_catalog(singleton, revision) VALUES (1, lower(hex(randomblob(16)))) ON CONFLICT(singleton) DO NOTHING;
CREATE TABLE IF NOT EXISTS tags (
    id TEXT NOT NULL PRIMARY KEY CHECK(length(id) = 32 AND id NOT GLOB '*[^0-9a-f]*'),
    name TEXT NOT NULL,
    name_key TEXT NOT NULL,
    color TEXT NOT NULL CHECK(color <> ''),
    timeline_id TEXT REFERENCES timelines(id) ON DELETE CASCADE,
    created_at TEXT NOT NULL
);
-- Backstop for the availability rule enforced by the writers: one name per
-- timeline and among global tags. Global-versus-local clashes are checked
-- in the catalog write transaction.
CREATE UNIQUE INDEX IF NOT EXISTS tags_name ON tags(COALESCE(timeline_id, ''), name_key);
CREATE TABLE IF NOT EXISTS message_tags (
    message_id TEXT NOT NULL REFERENCES messages(id) ON DELETE CASCADE,
    tag_id TEXT NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
    PRIMARY KEY(message_id, tag_id)
);
CREATE INDEX IF NOT EXISTS message_tags_tag ON message_tags(tag_id);
CREATE TABLE IF NOT EXISTS message_tag_states (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    message_id TEXT NOT NULL UNIQUE REFERENCES messages(id) ON DELETE CASCADE,
    timeline_id TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS message_tag_states_timeline ON message_tag_states(timeline_id, sequence);
CREATE TRIGGER IF NOT EXISTS tag_state_cursor AFTER INSERT ON message_tag_states BEGIN
    UPDATE timelines SET tag_cursor = NEW.sequence WHERE id = NEW.timeline_id;
END;
CREATE TRIGGER IF NOT EXISTS tag_recall_intent AFTER INSERT ON retractions BEGIN
    DELETE FROM message_tags WHERE message_id = NEW.message_id;
    DELETE FROM message_tag_states WHERE message_id = NEW.message_id;
END;
CREATE TRIGGER IF NOT EXISTS tag_timeline_removed BEFORE DELETE ON timelines
WHEN EXISTS (SELECT 1 FROM tags WHERE timeline_id = OLD.id) BEGIN
    UPDATE tag_catalog SET revision = lower(hex(randomblob(16))) WHERE singleton = 1;
END;`

func migrateTags(ctx context.Context, tx *sql.Tx) error {
	// A whole-timeline high-water mark, like favorite_cursor: deleting a
	// recalled message's state row must not move history snapshots backwards.
	exists, err := columnExists(ctx, tx, "timelines", "tag_cursor")
	if err != nil {
		return err
	}
	if !exists {
		if _, err := tx.ExecContext(ctx, `ALTER TABLE timelines ADD COLUMN tag_cursor INTEGER NOT NULL DEFAULT 0`); err != nil {
			return fmt.Errorf("add timelines.tag_cursor: %w", err)
		}
	}
	if err := dropTagColorCheck(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, tagsSchema); err != nil {
		return fmt.Errorf("install tags: %w", err)
	}
	return nil
}

// dropTagColorCheck rebuilds a tags table created with the nine-color CHECK,
// keeping every tag, assignment, ID and index. SQLite cannot drop a CHECK in
// place, and with foreign keys on, dropping tags would cascade-delete
// message_tags; renaming also rewrites the references of other tables and
// triggers. So both tables are moved aside together, the triggers and indexes
// that name them are dropped, tagsSchema recreates all of them, and the rows
// are copied back before the legacy tables (child first) are dropped. It runs
// inside the schema transaction and is a no-op once the CHECK is gone.
func dropTagColorCheck(ctx context.Context, tx *sql.Tx) error {
	var definition string
	err := tx.QueryRowContext(ctx, `SELECT sql FROM sqlite_schema WHERE type='table' AND name='tags'`).Scan(&definition)
	if errors.Is(err, sql.ErrNoRows) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("inspect tags: %w", err)
	}
	if !strings.Contains(definition, "CHECK(color IN (") {
		return nil
	}
	if _, err := tx.ExecContext(ctx, `
DROP TRIGGER IF EXISTS tag_recall_intent;
DROP TRIGGER IF EXISTS tag_timeline_removed;
DROP INDEX IF EXISTS tags_name;
DROP INDEX IF EXISTS message_tags_tag;
ALTER TABLE message_tags RENAME TO legacy_message_tags;
ALTER TABLE tags RENAME TO legacy_tags;`+tagsSchema+`
INSERT INTO tags(id, name, name_key, color, timeline_id, created_at)
    SELECT id, name, name_key, color, timeline_id, created_at FROM legacy_tags;
INSERT INTO message_tags(message_id, tag_id) SELECT message_id, tag_id FROM legacy_message_tags;
DROP TABLE legacy_message_tags;
DROP TABLE legacy_tags;`); err != nil {
		return fmt.Errorf("drop the tag color check: %w", err)
	}
	return nil
}
