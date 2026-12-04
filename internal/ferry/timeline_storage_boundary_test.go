package ferry

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestTimelineFileInsertLateFailureRollsBack(t *testing.T) {
	s := openTestStore(t)
	ctx := addSyntheticRoom(t, s, "Upload")
	dev := syntheticDevice(t, s)
	// As with losing a RETURNING row to cancellation, getting an error is
	// not itself evidence that SQLite undid the write. FAIL (unlike ABORT)
	// preserves writes made before the trigger fired, without a timing race.
	if _, err := s.db.Exec(`CREATE TEMP TRIGGER fail_upload AFTER INSERT ON messages
		BEGIN SELECT RAISE(FAIL, 'injected late insert failure'); END`); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CreateFileForDevice(ctx, dev, "test.txt", "text/plain", strings.NewReader("test")); err == nil || !strings.Contains(err.Error(), "injected late insert failure") {
		t.Fatalf("expected late insert failure, got %v", err)
	}
	catalogDBCount(t, s, 0, `SELECT COUNT(*) FROM messages`)
	if entries, err := os.ReadDir(s.blobsDir); err != nil || len(entries) != 0 {
		t.Fatalf("blobs after failed insert: %v, %v", entries, err)
	}
}

func TestTimelineRecallReplaysAfterUnlink(t *testing.T) {
	s := openTestStore(t)
	ctx := addSyntheticRoom(t, s, "Recall")
	dev := syntheticDevice(t, s)
	id := catalogFile(t, s, dev, timelineID(ctx), "test").ID
	if _, err := s.db.Exec(`INSERT INTO retractions(message_id,timeline_id) VALUES (?,?)`, id, timelineID(ctx)); err != nil {
		t.Fatal(err)
	}
	// Simulate a stop between unlink and the completion commit. ENOENT
	// for the blob alone isn't enough if its directory is unavailable.
	if err := os.Remove(filepath.Join(s.blobsDir, id+".blob")); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(s.blobsDir, s.blobsDir+".aside"); err != nil {
		t.Fatal(err)
	}
	if err := s.finishTimelineRetraction(ctx, timelineID(ctx), id); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected directory error, got %v", err)
	}
	catalogDBCount(t, s, 1, `SELECT COUNT(*) FROM retractions WHERE message_id=? AND sequence IS NULL`, id)
	catalogDBCount(t, s, 1, `SELECT COUNT(*) FROM messages WHERE id=?`, id)
	if err := os.Rename(s.blobsDir+".aside", s.blobsDir); err != nil {
		t.Fatal(err)
	}
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := OpenStore(ctx, filepath.Dir(s.blobsDir))
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	catalogDBCount(t, reopened, 0, `SELECT COUNT(*) FROM messages WHERE id=?`, id)
	ids, cursor, err := reopened.ListRetractions(ctx, 0, 10)
	if err != nil || len(ids) != 1 || ids[0] != id || cursor <= 0 {
		t.Fatalf("recalls after replay: %v, cursor %d, %v", ids, cursor, err)
	}
}
