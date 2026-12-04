package ferry

import (
	"context"
	"crypto/sha256"
	"strings"
	"testing"
	"time"
)

func TestStaleDevicesAreRemovedOnceAMonth(t *testing.T) {
	ctx := context.Background()
	store := openTestStore(t)
	now := time.Now().UTC()
	join := func(name string, lastSeen time.Duration) Device {
		t.Helper()
		device, err := store.CreateDevice(ctx, name, sha256.Sum256([]byte(name)))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := store.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`,
			now.Add(-lastSeen).Format(time.RFC3339Nano), device.ID); err != nil {
			t.Fatal(err)
		}
		return device
	}
	const day = 24 * time.Hour
	recent, gone := join("Recent", time.Hour), join("Gone", 200*day)
	tool, quiet := join("Tool owner", 200*day), join("Quiet", 150*day)
	if _, err := store.db.ExecContext(ctx, `INSERT INTO device_photos (device_id, revision, media_type, data) VALUES (?, ?, 'image/png', ?)`,
		gone.ID, strings.Repeat("a", 16), []byte{1}); err != nil {
		t.Fatal(err)
	}
	hash := sha256.Sum256([]byte("token"))
	if _, err := store.db.ExecContext(ctx, `INSERT INTO integration_tokens (id, device_id, name, scope, token_hash, last4) VALUES (?, ?, 'Tool', 'read', ?, 'abcd')`,
		strings.Repeat("b", 32), tool.ID, hash[:]); err != nil {
		t.Fatal(err)
	}
	left := func() map[string]bool {
		t.Helper()
		rows, err := store.db.QueryContext(ctx, `SELECT id FROM devices`)
		if err != nil {
			t.Fatal(err)
		}
		defer rows.Close()
		ids := map[string]bool{}
		for rows.Next() {
			var id string
			if err := rows.Scan(&id); err != nil {
				t.Fatal(err)
			}
			ids[id] = true
		}
		return ids
	}

	removed, err := store.removeStaleDevices(ctx, now)
	if err != nil || removed != 1 {
		t.Fatalf("removed %d, %v; want only the device unseen for over six months", removed, err)
	}
	if ids := left(); len(ids) != 3 || !ids[recent.ID] || !ids[tool.ID] || !ids[quiet.ID] {
		t.Fatalf("devices left: %v", ids)
	}
	var photos int
	if err := store.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM device_photos`).Scan(&photos); err != nil || photos != 0 {
		t.Fatalf("photos left: %d, %v", photos, err)
	}

	// Within the month nothing runs again, even for a device that has become stale meanwhile.
	if _, err := store.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`, now.Add(-300*day).Format(time.RFC3339Nano), quiet.ID); err != nil {
		t.Fatal(err)
	}
	if removed, err := store.removeStaleDevices(ctx, now.Add(29*day)); err != nil || removed != 0 {
		t.Fatalf("second run inside the month removed %d, %v", removed, err)
	}
	// A month later, with nobody seen for over a month, the server may simply have been off: nothing is removed.
	if removed, err := store.removeStaleDevices(ctx, now.Add(40*day)); err != nil || removed != 0 || len(left()) != 3 {
		t.Fatalf("run without recent contact removed %d, %v", removed, err)
	}
	// Once someone is back, the stale device goes; the token owner and the recent device stay.
	later := now.Add(41 * day)
	if _, err := store.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`, later.Format(time.RFC3339Nano), recent.ID); err != nil {
		t.Fatal(err)
	}
	if removed, err := store.removeStaleDevices(ctx, later); err != nil || removed != 1 {
		t.Fatalf("run after contact removed %d, %v", removed, err)
	}
	if ids := left(); len(ids) != 2 || !ids[recent.ID] || !ids[tool.ID] {
		t.Fatalf("devices left: %v", ids)
	}
}

func TestUnrecordedContactCountsFromTheUpgrade(t *testing.T) {
	ctx := context.Background()
	store := openTestStore(t)
	now := time.Now().UTC()
	const day = 24 * time.Hour
	// A device from a release that did not record contact: joined long ago, no last_seen_at.
	old, err := store.CreateDevice(ctx, "Old", sha256.Sum256([]byte("old")))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.ExecContext(ctx, `UPDATE devices SET created_at = ?, last_seen_at = NULL WHERE id = ?`,
		now.Add(-300*day).Format(time.RFC3339Nano), old.ID); err != nil {
		t.Fatal(err)
	}
	active, err := store.CreateDevice(ctx, "Active", sha256.Sum256([]byte("active")))
	if err != nil {
		t.Fatal(err)
	}
	seen := func(at time.Time) {
		t.Helper()
		if _, err := store.db.ExecContext(ctx, `UPDATE devices SET last_seen_at = ? WHERE id = ?`, at.Format(time.RFC3339Nano), active.ID); err != nil {
			t.Fatal(err)
		}
	}
	seen(now)
	if removed, err := store.removeStaleDevices(ctx, now); err != nil || removed != 0 {
		t.Fatalf("removed %d, %v right after the upgrade; want 0", removed, err)
	}
	later := now.Add(200 * day)
	seen(later)
	if removed, err := store.removeStaleDevices(ctx, later); err != nil || removed != 1 {
		t.Fatalf("removed %d, %v six months after the upgrade; want the old device", removed, err)
	}
}
