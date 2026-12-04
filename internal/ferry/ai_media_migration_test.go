package ferry

import (
	"bytes"
	"path/filepath"
	"testing"
)

func TestAIMediaUpgradeOldJobs(t *testing.T) {
	f := newJobsFixture(t)
	f.start()
	old := f.input("prompt", "legacy text")
	f.req("POST", f.root+"/interactions", f.owner.Token, old, 201)
	oldJob := f.claim(false, 200)
	if oldJob == nil || oldJob.ID != old["id"] {
		t.Fatal("missing old receipt")
	}
	// The admission identity for a non-media request must remain exactly the
	// JSON digest old versions stored, not the digest of a new null/empty key.
	legacy := struct{ ID, Revision, Kind, Text, Callback string }{oldJob.ID, f.settings.Revision, "prompt", "legacy text", ""}
	want, err := aiDigest(legacy)
	if err != nil {
		t.Fatal(err)
	}
	var stored []byte
	if err := f.store.db.QueryRow(`SELECT admission FROM ai_jobs WHERE id=?`, oldJob.ID).Scan(&stored); err != nil || !bytes.Equal(want, stored) {
		t.Fatal("changed legacy admission", err)
	}
	// Restore the pre-media columns and the pre-media trigger/view names.
	// CREATE IF NOT EXISTS alone would leave stale authorization installed.
	_, err = f.store.db.Exec(`DROP VIEW ai_valid_sources;
	 DROP TRIGGER ai_recall_intent; DROP TRIGGER ai_message_edited; DROP TRIGGER ai_file_changed; DROP TRIGGER ai_file_removed;
	 DROP TABLE ai_job_files; ALTER TABLE ai_jobs DROP COLUMN file_count; ALTER TABLE ai_clients DROP COLUMN media_version;
	 CREATE VIEW ai_valid_sources AS SELECT id FROM ai_jobs;
	 CREATE TRIGGER ai_recall_intent AFTER INSERT ON retractions BEGIN SELECT 1; END;
	 CREATE TRIGGER ai_message_edited AFTER INSERT ON message_edits BEGIN SELECT 1; END;`)
	if err != nil {
		t.Fatal(err)
	}
	s, err := OpenStore(t.Context(), filepath.Dir(f.store.blobsDir))
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	f.store = s
	f.h = NewHandler(s, HandlerOptions{})
	f.status()
	if f.settings.Online || f.settings.MediaVersion != 0 || f.receipt(oldJob.ID) != "unknown" {
		t.Fatal("upgrade armed an old lease")
	}
	catalogDBCount(t, s, 1, `SELECT COUNT(*) FROM ai_jobs WHERE id=? AND file_count=0 AND admission=?`, oldJob.ID, want)
	catalogDBCount(t, s, 1, `SELECT COUNT(*) FROM ai_clients WHERE client=? AND media_version=0 AND heartbeat=0`, f.client)
	f.client = testAIID(t)
	f.mediaStart()
	a := f.mediaFile(f.root, f.owner.Token, "", "after upgrade")
	q := f.mediaInput("", a.ID)
	f.req("POST", f.root+"/interactions", f.owner.Token, q, 201)
	f.req("DELETE", f.root+"/messages/"+a.ID, f.peer.Token, nil, 200)
	if f.receipt(q["id"].(string)) != "cancelled" || f.mediaClaim() != nil {
		t.Fatal("legacy view or trigger survived upgrade")
	}
}
