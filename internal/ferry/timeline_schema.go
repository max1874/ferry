package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
)

const defaultTimelineID = "default"

var ErrTimelineNotFound = errors.New("timeline not found")

type timelineContextKey struct{}

func withTimeline(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, timelineContextKey{}, id)
}

func timelineID(ctx context.Context) string {
	if id, scoped := ctx.Value(timelineContextKey{}).(string); scoped {
		return id // Even a malformed explicit scope must never fall back to default.
	}
	return defaultTimelineID
}

const timelinesSchema = `
CREATE TABLE IF NOT EXISTS timelines (
    id TEXT NOT NULL PRIMARY KEY CHECK(id = 'default' OR (length(id) = 32 AND id NOT GLOB '*[^0-9a-f]*')),
    name TEXT NOT NULL,
    archive_id TEXT NOT NULL UNIQUE DEFAULT (lower(hex(randomblob(16)))),
    revision TEXT NOT NULL DEFAULT (lower(hex(randomblob(16))))
);`

// Unlike edits and favorites, durable recall intents must survive removal of
// their container. A cascading FK would lose the only record of blobs still
// needing unlink; a restricting FK would keep the room writable during unlink.
// Enforce admission at INSERT, and allow retirement only after intent capture.
const scopedTriggers = `
CREATE INDEX IF NOT EXISTS messages_timeline_sequence ON messages(timeline_id, sequence);
CREATE INDEX IF NOT EXISTS retractions_timeline_sequence ON retractions(timeline_id, sequence);
CREATE TRIGGER IF NOT EXISTS message_requires_timeline BEFORE INSERT ON messages
WHEN NOT EXISTS (SELECT 1 FROM timelines WHERE id = NEW.timeline_id) BEGIN
    SELECT RAISE(ABORT, 'timeline not found');
END;
CREATE TRIGGER IF NOT EXISTS message_keeps_timeline BEFORE UPDATE OF timeline_id ON messages
WHEN NEW.timeline_id != OLD.timeline_id BEGIN
    SELECT RAISE(ABORT, 'cannot move a message');
END;
CREATE TRIGGER IF NOT EXISTS recall_requires_timeline BEFORE INSERT ON retractions
WHEN NOT EXISTS (SELECT 1 FROM messages m JOIN timelines t ON t.id = m.timeline_id
                 WHERE m.id = NEW.message_id AND m.timeline_id = NEW.timeline_id) BEGIN
    SELECT RAISE(ABORT, 'invalid retraction timeline');
END;
CREATE TRIGGER IF NOT EXISTS recall_keeps_timeline BEFORE UPDATE OF timeline_id ON retractions
WHEN NEW.timeline_id != OLD.timeline_id BEGIN
    SELECT RAISE(ABORT, 'cannot move a retraction');
END;
CREATE TRIGGER IF NOT EXISTS timeline_keeps_id BEFORE UPDATE OF id ON timelines
WHEN NEW.id != OLD.id BEGIN
    SELECT RAISE(ABORT, 'cannot change timeline id');
END;
CREATE TRIGGER IF NOT EXISTS timeline_requires_recalls BEFORE DELETE ON timelines
WHEN OLD.id = 'default' OR EXISTS (
    SELECT 1 FROM messages m WHERE m.timeline_id = OLD.id AND NOT EXISTS (
        SELECT 1 FROM retractions r WHERE r.message_id = m.id AND r.timeline_id = m.timeline_id AND r.sequence IS NULL
    )
) BEGIN
    SELECT RAISE(ABORT, 'cannot delete default or leave messages without recall intents');
END;
CREATE TRIGGER IF NOT EXISTS timeline_revision_message AFTER INSERT ON messages BEGIN
    UPDATE timelines SET revision = lower(hex(randomblob(16))), message_cursor = NEW.sequence WHERE id = NEW.timeline_id;
END;
CREATE TRIGGER IF NOT EXISTS timeline_revision_edit AFTER INSERT ON message_edits BEGIN
    UPDATE timelines SET revision = lower(hex(randomblob(16))), edit_cursor = NEW.sequence WHERE id = (SELECT timeline_id FROM messages WHERE id = NEW.message_id);
END;
CREATE TRIGGER IF NOT EXISTS timeline_revision_favorite AFTER INSERT ON message_favorites BEGIN
    UPDATE timelines SET revision = lower(hex(randomblob(16))), favorite_cursor = NEW.sequence WHERE id = (SELECT timeline_id FROM messages WHERE id = NEW.message_id);
    UPDATE messages SET history_starred = NEW.favorite WHERE id = NEW.message_id AND history_starred IS NOT NULL;
END;
CREATE TRIGGER IF NOT EXISTS timeline_revision_recall AFTER INSERT ON retractions BEGIN
    UPDATE timelines SET revision = lower(hex(randomblob(16))) WHERE id = NEW.timeline_id;
    UPDATE messages SET history_starred = NULL WHERE id = NEW.message_id;
    UPDATE message_edits SET live_timeline_id = NULL WHERE message_id = NEW.message_id;
    UPDATE message_favorites SET live_timeline_id = NULL WHERE message_id = NEW.message_id;
END;`

func migrateTimelines(ctx context.Context, tx *sql.Tx) error {
	if _, err := tx.ExecContext(ctx, timelinesSchema); err != nil {
		return fmt.Errorf("create timelines: %w", err)
	}
	var legacy bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS (SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = 'export_state')`).Scan(&legacy); err != nil {
		return err
	}
	if legacy {
		// Existing folder-export receipts identify this exact archive and revision.
		// Do not recompute either from messages or advance a trigger while migrating.
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO timelines (id,name,archive_id,revision)
			SELECT 'default','Default',archive_id,revision FROM export_state WHERE singleton = 1
			ON CONFLICT(id) DO NOTHING; -- export_state again: an older release ran on this database
			DROP TRIGGER IF EXISTS export_on_message;
			DROP TRIGGER IF EXISTS export_on_edit;
			DROP TRIGGER IF EXISTS export_on_recall;
			DROP TRIGGER IF EXISTS export_on_favorite;
			DROP TRIGGER IF EXISTS export_message_insert;
			DROP TRIGGER IF EXISTS export_message_update;
			DROP TRIGGER IF EXISTS export_message_delete;
			DROP TRIGGER IF EXISTS export_retraction_insert;
			DROP TRIGGER IF EXISTS export_favorite_insert;
			DROP TRIGGER IF EXISTS export_favorite_delete;
			DROP TABLE export_state;`); err != nil {
			return fmt.Errorf("migrate archive identity: %w", err)
		}
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO timelines(id,name) VALUES ('default','Default') ON CONFLICT(id) DO NOTHING`); err != nil {
		return err
	}
	if err := migrateHistory(ctx, tx); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, scopedTriggers); err != nil {
		return fmt.Errorf("install timeline constraints: %w", err)
	}
	return nil
}
