package ferry

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"fmt"
)

// A token's immutable timeline_id is deliberately NOT an FK: deleting a room
// must neither retarget its credential nor erase its owner's management record.
// Only the active singleton points at a live room.
const aiSchema = `
CREATE TABLE IF NOT EXISTS ai_binding (
    singleton INTEGER PRIMARY KEY CHECK(singleton=1),
    timeline_id TEXT REFERENCES timelines(id) CHECK(timeline_id IS NULL OR timeline_id!='default'),
    enabled INTEGER NOT NULL CHECK(enabled IN (0,1) AND (enabled=0 OR timeline_id IS NOT NULL)),
    generation TEXT NOT NULL CHECK(length(generation)=32),
    toggle_from TEXT,
    token_key BLOB NOT NULL CHECK(length(token_key)=32)
);
CREATE INDEX IF NOT EXISTS integration_tokens_device ON integration_tokens(device_id);
CREATE UNIQUE INDEX IF NOT EXISTS integration_bridge_timeline ON integration_tokens(timeline_id) WHERE scope='ai_bridge';
CREATE TRIGGER IF NOT EXISTS integration_keeps_grant BEFORE UPDATE OF id,device_id,scope,timeline_id ON integration_tokens
WHEN NEW.id IS NOT OLD.id OR NEW.device_id IS NOT OLD.device_id OR NEW.scope IS NOT OLD.scope OR NEW.timeline_id IS NOT OLD.timeline_id BEGIN
    SELECT RAISE(ABORT,'cannot change credential grant');
END;
CREATE TRIGGER IF NOT EXISTS integration_bridge_rotate AFTER UPDATE OF token_hash ON integration_tokens WHEN OLD.scope='ai_bridge' BEGIN
    UPDATE ai_binding SET generation=lower(hex(randomblob(16))),toggle_from=NULL WHERE timeline_id=OLD.timeline_id;
END;
-- Also triggered by the FK cascade when the owning device is revoked.
CREATE TRIGGER IF NOT EXISTS integration_bridge_revoke AFTER DELETE ON integration_tokens WHEN OLD.scope='ai_bridge' BEGIN
    UPDATE ai_binding SET generation=lower(hex(randomblob(16))),toggle_from=NULL WHERE timeline_id=OLD.timeline_id;
END;
`

func migrateAISchema(ctx context.Context, tx *sql.Tx) ([]byte, error) {
	if _, err := tx.ExecContext(ctx, integrationTokensSchema); err != nil {
		return nil, err
	}
	exists, err := columnExists(ctx, tx, "integration_tokens", "timeline_id")
	if err != nil {
		return nil, err
	}
	if !exists {
		// The shipped seven-column table has a CHECK admitting only the two
		// legacy scopes. SQLite cannot widen it in place. Do not silently
		// discard additional columns of an unknown schema. Copy all rows,
		// including rowids (management list order), without reissuing secrets.
		// No released legacy table references integration_tokens. A rename +
		// drop with inbound FKs could cascade-delete unknown associations.
		var columns int
		var referenced bool
		if err := tx.QueryRowContext(ctx, `SELECT (SELECT COUNT(*) FROM pragma_table_info('integration_tokens')),
			EXISTS(SELECT 1 FROM sqlite_schema s,pragma_foreign_key_list(s.name) f
			WHERE s.type='table' AND f."table"='integration_tokens' COLLATE NOCASE)`).Scan(&columns, &referenced); err != nil {
			return nil, err
		}
		if columns != 7 || referenced {
			return nil, fmt.Errorf("unrecognized integration token schema")
		}
		if _, err := tx.ExecContext(ctx, `ALTER TABLE integration_tokens RENAME TO legacy_integration_tokens;`+integrationTokensSchema+`
			INSERT INTO integration_tokens(rowid,id,device_id,name,scope,token_hash,last4,last_seen_at)
			SELECT rowid,id,device_id,name,scope,token_hash,last4,last_seen_at FROM legacy_integration_tokens;
			DROP TABLE legacy_integration_tokens;`); err != nil {
			return nil, err
		}
	}
	if _, err := tx.ExecContext(ctx, aiSchema+aiJobsSchema+aiArtifactSchema); err != nil {
		return nil, err
	}
	if err := migrateAIControls(ctx, tx); err != nil {
		return nil, err
	}
	if err := migrateAIMedia(ctx, tx); err != nil {
		return nil, err
	}
	// The keyed hash is for bridge credentials only. Preserve the key on
	// upgrade/restart; never rotate legacy bearer hashes as part of migration.
	var seed [sha256.Size]byte
	if _, err := rand.Read(seed[:]); err != nil {
		return nil, err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO ai_binding(singleton,enabled,generation,token_key) VALUES(1,0,lower(hex(randomblob(16))),?)
		ON CONFLICT(singleton) DO NOTHING`, seed[:]); err != nil {
		return nil, err
	}
	// A restart cannot distinguish an ordinary shutdown from a restored DB.
	// Never re-arm old leases, buttons, heartbeat or private waiting work.
	if _, err := tx.ExecContext(ctx, `UPDATE ai_binding SET generation=lower(hex(randomblob(16))),toggle_from=NULL WHERE timeline_id IS NOT NULL`); err != nil {
		return nil, err
	}
	var key []byte
	err = tx.QueryRowContext(ctx, `SELECT token_key FROM ai_binding WHERE singleton=1`).Scan(&key)
	return key, err
}
