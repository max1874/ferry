package ferry

import (
	"context"
	"database/sql"
	"fmt"
)

// The scoped triggers maintain two seekable views of creation order. A NULL
// history_starred means a durable recall intent: even a pending bulk clear must
// not force readers to walk thousands of hidden rows. message_favorites remains
// the versioned source of truth (including explicit unstars).
func migrateHistory(ctx context.Context, tx *sql.Tx) error {
	installed, err := columnExists(ctx, tx, "messages", "history_starred")
	if err != nil || installed {
		return err
	}
	_, err = tx.ExecContext(ctx, `
		ALTER TABLE messages ADD COLUMN history_starred INTEGER DEFAULT 0 CHECK(history_starred IN (0,1));
		UPDATE messages SET history_starred=1 WHERE id IN (SELECT message_id FROM message_favorites WHERE favorite=1);
		UPDATE messages SET history_starred=NULL WHERE EXISTS (SELECT 1 FROM retractions WHERE message_id=messages.id);
		CREATE INDEX history_live_sequence ON messages(timeline_id,sequence) WHERE history_starred IS NOT NULL;
		CREATE INDEX history_star_sequence ON messages(timeline_id,sequence) WHERE history_starred=1;

		-- Key the forward delta streams by live scope as well. Joining from
		-- messages by ID would scan and sort the timeline on every empty poll.
		ALTER TABLE message_edits ADD COLUMN live_timeline_id TEXT;
		UPDATE message_edits SET live_timeline_id=m.timeline_id FROM messages m
		    WHERE message_id=m.id AND m.history_starred IS NOT NULL;
		CREATE INDEX live_edit_sequence ON message_edits(live_timeline_id,sequence) WHERE live_timeline_id IS NOT NULL;
		ALTER TABLE message_favorites ADD COLUMN live_timeline_id TEXT;
		UPDATE message_favorites SET live_timeline_id=m.timeline_id FROM messages m
		    WHERE message_id=m.id AND m.history_starred IS NOT NULL;
		CREATE INDEX live_favorite_sequence ON message_favorites(live_timeline_id,sequence) WHERE live_timeline_id IS NOT NULL;

		ALTER TABLE timelines ADD COLUMN message_cursor INTEGER NOT NULL DEFAULT 0;
		ALTER TABLE timelines ADD COLUMN edit_cursor INTEGER NOT NULL DEFAULT 0;
		ALTER TABLE timelines ADD COLUMN favorite_cursor INTEGER NOT NULL DEFAULT 0;
		UPDATE timelines SET message_cursor=h.mc, edit_cursor=h.ec, favorite_cursor=h.fc FROM (
		    SELECT m.timeline_id, max(m.sequence) mc, coalesce(max(e.sequence),0) ec, coalesce(max(f.sequence),0) fc
		    FROM messages m LEFT JOIN message_edits e ON e.message_id=m.id LEFT JOIN message_favorites f ON f.message_id=m.id
		    GROUP BY m.timeline_id
		) h WHERE id=h.timeline_id;

		DROP TRIGGER IF EXISTS timeline_revision_message;
		DROP TRIGGER IF EXISTS timeline_revision_edit;
		DROP TRIGGER IF EXISTS timeline_revision_favorite;
		DROP TRIGGER IF EXISTS timeline_revision_recall;`)
	if err != nil {
		return fmt.Errorf("migrate history indexes: %w", err)
	}
	return nil
}
