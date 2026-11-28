package ferry

import (
	"context"
	"database/sql"
	"fmt"
)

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
    color TEXT NOT NULL CHECK(color IN ('gray','red','orange','yellow','green','teal','blue','purple','pink')),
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
	if _, err := tx.ExecContext(ctx, tagsSchema); err != nil {
		return fmt.Errorf("install tags: %w", err)
	}
	return nil
}
