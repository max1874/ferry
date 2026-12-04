package ferry

import (
	"bytes"
	"database/sql"
	"path/filepath"
	"testing"
)

// Create the token table as shipped in 4f516ef, not from today's schema.
const legacyIntegrationsFixture = `CREATE TABLE integration_tokens (
 id TEXT NOT NULL PRIMARY KEY CHECK(length(id)=32),device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
 name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 64),scope TEXT NOT NULL CHECK(scope IN ('read','read_write')),
 token_hash BLOB NOT NULL UNIQUE CHECK(length(token_hash)=32),last4 TEXT NOT NULL CHECK(length(last4)=4));
 CREATE INDEX integration_tokens_device ON integration_tokens(device_id);`

func TestLocalAIMigrationLegacyTokens(t *testing.T) {
	t.Run("six columns", func(t *testing.T) { testLocalAIMigrationLegacyTokens(t, false) })
	t.Run("PR58 last use", func(t *testing.T) { testLocalAIMigrationLegacyTokens(t, true) })
}
func testLocalAIMigrationLegacyTokens(t *testing.T, withLastSeen bool) {
	ctx, dir := t.Context(), t.TempDir()
	seedSingletonArchive(t, dir, "")
	db, err := sql.Open("sqlite", filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	if _, err := db.Exec(`CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT NOT NULL,token_hash BLOB UNIQUE NOT NULL,created_at TEXT NOT NULL);
 INSERT INTO devices VALUES('` + oldArchiveID + `','Mac',randomblob(32),'2026-11-01T00:00:00Z');` + legacyIntegrationsFixture); err != nil {
		t.Fatal(err)
	}
	lastSeen := ""
	if withLastSeen {
		lastSeen = "2026-12-01T12:34:56Z"
		if _, err := db.Exec(`ALTER TABLE integration_tokens ADD COLUMN last_seen_at TEXT`); err != nil {
			t.Fatal(err)
		}
	}
	type expected struct {
		rowid                int
		id, name, scope, raw string
		hash                 [32]byte
	}
	rows := []expected{{rowid: 19, id: oldMessageID, name: "Reader", scope: "read"}, {rowid: 43, id: oldFileID, name: "Writer", scope: "read_write"}}
	for i := range rows {
		r := &rows[i]
		r.raw, r.hash, err = newIntegrationToken()
		if err != nil {
			t.Fatal(err)
		}
		if _, err := db.Exec(`INSERT INTO integration_tokens(rowid,id,device_id,name,scope,token_hash,last4) VALUES (?,?,?,?,?,?,?)`, r.rowid, r.id, oldArchiveID, r.name, r.scope, r.hash[:], r.raw[len(r.raw)-4:]); err != nil {
			t.Fatal(err)
		}
	}
	if withLastSeen {
		if _, err := db.Exec(`UPDATE integration_tokens SET last_seen_at=?`, lastSeen); err != nil {
			t.Fatal(err)
		}
	}
	if err := db.Close(); err != nil {
		t.Fatal(err)
	}
	for range 2 {
		s := openIntegrationStore(t, dir)
		state, _, err := s.readAIStatus(ctx, s.db)
		if err != nil || state.Enabled || state.TimelineID != "" {
			t.Fatal("migration armed an integration", err)
		}
		entries, err := s.listIntegrations(ctx)
		if err != nil || len(entries) != len(rows) {
			t.Fatal("lost legacy credentials", err)
		}
		for i, r := range rows {
			var rowid int
			var stored []byte
			var unbound bool
			if err := s.db.QueryRow(`SELECT rowid,token_hash,timeline_id IS NULL FROM integration_tokens WHERE id=?`, r.id).Scan(&rowid, &stored, &unbound); err != nil {
				t.Fatal(err)
			}
			if rowid != r.rowid || !bytes.Equal(stored, r.hash[:]) || !unbound || entries[i].integrationMetadata != (integrationMetadata{ID: r.id, Name: r.name, Scope: r.scope, Last4: r.raw[len(r.raw)-4:]}) || entries[i].LastUsedAt != lastSeen || entries[i].DeviceID != oldArchiveID {
				t.Fatal("changed token hash, metadata, order, last use or scope")
			}
			dev, scope, err := s.authenticateIntegration(ctx, r.raw)
			if err != nil || dev.ID != oldArchiveID || scope != r.scope {
				t.Fatal("legacy credential no longer authenticates")
			}
		}
		var archive, revision string
		if err := s.db.QueryRow(`SELECT archive_id,revision FROM timelines WHERE id='default'`).Scan(&archive, &revision); err != nil || archive != oldArchiveID || revision != oldRevision {
			t.Fatal("migration changed Default", err)
		}
		if err := s.Close(); err != nil {
			t.Fatal(err)
		}
	}
}

func TestLocalAIMigrationRejectsUnknownCascadesAtomically(t *testing.T) {
	dir := t.TempDir()
	db, err := sql.Open("sqlite", filepath.Join(dir, "ferry.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	_, err = db.Exec(`CREATE TABLE devices(id TEXT PRIMARY KEY,name TEXT NOT NULL,token_hash BLOB UNIQUE NOT NULL,created_at TEXT NOT NULL);
	INSERT INTO devices VALUES('` + oldArchiveID + `','Mac',randomblob(32),'2026-11-01T00:00:00Z');` + legacyIntegrationsFixture + `
	INSERT INTO integration_tokens VALUES('` + oldMessageID + `','` + oldArchiveID + `','Old Reader','read',randomblob(32),'test');
	CREATE TABLE historical_grants(token TEXT REFERENCES integration_tokens(id) ON DELETE CASCADE,expired INTEGER);
	INSERT INTO historical_grants VALUES('` + oldMessageID + `',1)`)
	if err != nil {
		t.Fatal(err)
	}
	if s, err := OpenStore(t.Context(), dir); err == nil {
		s.Close()
		t.Fatal("did not refuse an unknown token schema")
	}
	var n int
	if err := db.QueryRow(`SELECT COUNT(*) FROM historical_grants h JOIN integration_tokens i ON i.id=h.token
	 WHERE h.expired=1 AND i.name='Old Reader' AND NOT EXISTS(SELECT 1 FROM pragma_table_info('integration_tokens') WHERE name='timeline_id')
	 AND NOT EXISTS(SELECT 1 FROM sqlite_schema WHERE name IN ('ai_binding','legacy_integration_tokens','timelines'))`).Scan(&n); err != nil || n != 1 {
		t.Fatal("failure modified legacy state", err)
	}
}
