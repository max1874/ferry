package ferry

import (
	"bytes"
	"context"
	"crypto/sha256"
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

func TestLocalAIBridgeOrphanNeverPivotsAfterReopen(t *testing.T) {
	dir, ctx := t.TempDir(), t.Context()
	s := openIntegrationStore(t, dir)
	h := NewHandler(s, HandlerOptions{})
	owner := catalogJoin(t, h)
	initial := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	retired := aiTestIssue(t, h, owner.Token, initial.TimelineID, 201)
	var stored []byte
	if err := s.db.QueryRow(`SELECT token_hash FROM integration_tokens WHERE id=?`, retired.ID).Scan(&stored); err != nil {
		t.Fatal(err)
	}
	plain := sha256.Sum256([]byte(retired.Token))
	fingerprint := s.bridgeDigest(retired.Token)
	if bytes.Equal(stored, plain[:]) || !bytes.Equal(stored, fingerprint[:]) {
		t.Fatal("AI credential does not use its keyed fingerprint")
	}
	// Seed the state left by pre-protection servers when an empty managed
	// timeline was removed. Its credential still exists with the retired ID.
	if _, err := s.db.Exec(`UPDATE ai_binding SET enabled=0,timeline_id=NULL,toggle_from=NULL,generation=lower(hex(randomblob(16))) WHERE timeline_id=?`, initial.TimelineID); err != nil {
		t.Fatal(err)
	}
	if _, err := s.db.Exec(`DELETE FROM timelines WHERE id=?`, initial.TimelineID); err != nil {
		t.Fatal(err)
	}
	replacement := aiTestToggle(t, h, owner.Token, aiTestStatus(t, h, owner.Token).Revision, true, 200)
	fresh := aiTestIssue(t, h, owner.Token, replacement.TimelineID, 201)
	if replacement.TimelineID == initial.TimelineID || retired.ID == fresh.ID {
		t.Fatal("reused retired identity")
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = openIntegrationStore(t, dir)
	h = NewHandler(s, HandlerOptions{})
	reopened := aiTestStatus(t, h, owner.Token)
	if !reopened.Enabled || reopened.TimelineID != replacement.TimelineID || reopened.Revision == replacement.Revision || reopened.Online {
		t.Fatal("restart lost prior state or failed to fence work")
	}
	entries, err := s.listIntegrations(ctx)
	if err != nil || len(entries) != 2 || entries[0].integrationMetadata != retired.integrationMetadata || entries[1].integrationMetadata != fresh.integrationMetadata {
		t.Fatal("reopen changed old or live scope associations", err)
	}
	aiTestGrant(t, s, aiTestPrincipal(t, s, retired.Token), ErrTimelineNotFound)
	if aiTestGrant(t, s, aiTestPrincipal(t, s, fresh.Token), nil) != reopened.Revision {
		t.Fatal("live token lost after reopen")
	}
	expired := integrationSettingsPath + "/" + retired.ID
	aiTestCall(t, h, owner.Token, "POST", expired+"/regenerate", "", 404)
	aiTestCall(t, h, owner.Token, "DELETE", expired, "", 204)
	if aiTestStatus(t, h, owner.Token).Revision != reopened.Revision {
		t.Fatal("revoking an obsolete association disturbed live work")
	}
	// Direct mutation would bypass the issue API. Refuse it at the storage boundary too.
	for _, q := range []string{`UPDATE integration_tokens SET timeline_id=? WHERE id=?`, `UPDATE integration_tokens SET device_id=? WHERE id=?`} {
		if _, err := s.db.Exec(q, initial.TimelineID, fresh.ID); err == nil {
			t.Fatal("mutable bridge grant")
		}
	}
	off := aiTestToggle(t, h, owner.Token, reopened.Revision, false, 200)
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	s = openIntegrationStore(t, dir)
	restored, _, err := s.readAIStatus(context.Background(), s.db)
	if err != nil || restored.Enabled || restored.TimelineID != off.TimelineID || restored.Revision == off.Revision {
		t.Fatal("restore enabled AI or failed to keep disabled identity", err)
	}
}
