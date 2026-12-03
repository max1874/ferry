package ferry

import "errors"

var errExportChanged = errors.New("the timeline changed during export")

// Grants bind to a persistent archive identity and a revision updated in the
// content transaction. No snapshot or archive bytes are staged on disk.
const exportStateSchema = `
CREATE TABLE IF NOT EXISTS export_state (
 singleton INTEGER PRIMARY KEY CHECK(singleton=1),
 archive_id TEXT NOT NULL CHECK(length(archive_id)=32),
 revision TEXT NOT NULL CHECK(length(revision)=32)
);
INSERT OR IGNORE INTO export_state VALUES(1,lower(hex(randomblob(16))),lower(hex(randomblob(16))));
CREATE TRIGGER IF NOT EXISTS export_message_insert AFTER INSERT ON messages BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
CREATE TRIGGER IF NOT EXISTS export_message_update AFTER UPDATE ON messages BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
CREATE TRIGGER IF NOT EXISTS export_message_delete AFTER DELETE ON messages BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
CREATE TRIGGER IF NOT EXISTS export_retraction_insert AFTER INSERT ON retractions BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
CREATE TRIGGER IF NOT EXISTS export_favorite_insert AFTER INSERT ON message_favorites BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
CREATE TRIGGER IF NOT EXISTS export_favorite_delete AFTER DELETE ON message_favorites BEGIN UPDATE export_state SET revision=lower(hex(randomblob(16))); END;
`
