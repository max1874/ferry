package ferry

import (
	"context"
	"database/sql"
)

// File contents are immutable in Ferry. Pin both the original message ID and
// its creation sequence, not a batch, name, path, or inferred range of rows.
// No FK on file_id: recall must invalidate the entire set, never shrink it.
const aiOriginalFile = `f.kind='file' AND f.history_starred IS NOT NULL
 AND f.blob_name=f.id||'.blob' AND NOT EXISTS(SELECT 1 FROM message_edits e WHERE e.message_id=f.id)
 AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=f.id)
 AND NOT EXISTS(SELECT 1 FROM ai_artifact_messages out WHERE out.message=f.id)`

const aiInvalidateFile = `UPDATE ai_jobs SET state=CASE state WHEN 'claimed' THEN 'unknown' ELSE 'cancelled' END,payload=NULL
 WHERE state IN ('queued','claimed') AND id IN (SELECT job FROM ai_job_files WHERE file_id=OLD.id);
 UPDATE ai_job_files SET stale=1 WHERE file_id=OLD.id AND stale=0;`

func migrateAIMedia(ctx context.Context, tx *sql.Tx) error {
	installed, err := columnExists(ctx, tx, "ai_clients", "media_version")
	if err != nil {
		return err
	}
	if !installed {
		// Replace pre-media definitions in the same transaction as the columns.
		if _, err = tx.ExecContext(ctx, `ALTER TABLE ai_clients ADD COLUMN media_version INTEGER NOT NULL DEFAULT 0 CHECK(media_version=0 OR (media_version=1 AND controls_version=2));
		 ALTER TABLE ai_jobs ADD COLUMN file_count INTEGER NOT NULL DEFAULT 0 CHECK(file_count BETWEEN 0 AND 16 AND (file_count=0 OR kind='prompt'));
		 DROP VIEW IF EXISTS ai_valid_sources;
		 DROP TRIGGER IF EXISTS ai_recall_intent;
		 DROP TRIGGER IF EXISTS ai_message_edited;`); err != nil {
			return err
		}
	}
	_, err = tx.ExecContext(ctx, `CREATE TABLE IF NOT EXISTS ai_job_files(
	 job TEXT NOT NULL REFERENCES ai_jobs(id) ON DELETE CASCADE,
	 position INTEGER NOT NULL CHECK(position BETWEEN 0 AND 15),
	 file_id TEXT NOT NULL, source_sequence INTEGER NOT NULL CHECK(source_sequence>0), blob_modified INTEGER NOT NULL,
	 stale INTEGER NOT NULL DEFAULT 0 CHECK(stale IN (0,1)),
	 PRIMARY KEY(job,position), UNIQUE(job,file_id));
	 CREATE INDEX IF NOT EXISTS ai_file_sources ON ai_job_files(file_id);
	 -- A storage-layer change to an admitted file is not a new grant, even
	 -- if its metadata later changes back. Stars do not change its identity.
	 CREATE TRIGGER IF NOT EXISTS ai_file_changed AFTER UPDATE OF file_name,media_type,file_size,blob_name,sender_device_id,kind ON messages
	 WHEN OLD.kind='file' AND (OLD.file_name IS NOT NEW.file_name OR OLD.media_type IS NOT NEW.media_type OR OLD.file_size IS NOT NEW.file_size
	 OR OLD.blob_name IS NOT NEW.blob_name OR OLD.sender_device_id IS NOT NEW.sender_device_id OR OLD.kind IS NOT NEW.kind) BEGIN
	 `+aiInvalidateFile+` END;
	 CREATE TRIGGER IF NOT EXISTS ai_file_removed AFTER DELETE ON messages WHEN OLD.kind='file' BEGIN
	 `+aiInvalidateFile+` END;`+aiSourceSchema)
	return err
}
