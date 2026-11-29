package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"
)

// Decided (Victor, 2026-11-28): once a month the server forgets the devices
// that have not contacted it for six months: the joined identity, its name in
// the Devices list and its shared photo. Their messages stay, and such a device
// can join again like any new one.
const maintenanceSchema = `
CREATE TABLE IF NOT EXISTS maintenance (
    task TEXT PRIMARY KEY,
    ran_at TEXT NOT NULL
);
`

const (
	staleDeviceAge      = 183 * 24 * time.Hour
	staleDeviceInterval = 30 * 24 * time.Hour
	staleDeviceTask     = "stale_devices"
)

// removeStaleDevices runs at most once per staleDeviceInterval, however often
// it is called, and returns how many devices it removed.
//
// Two things are never taken for staleness:
//   - A device that issued an API or AI token. A tool's requests do not record
//     contact for the device that issued its token, and removing the device
//     would silently stop the tool.
//   - Every device at once. If no device at all contacted the server within the
//     last interval, the server was switched off or its clock is wrong, and
//     nothing is removed.
func (s *Store) removeStaleDevices(ctx context.Context, now time.Time) (int, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return 0, fmt.Errorf("begin device cleanup: %w", err)
	}
	defer tx.Rollback()
	var ran string
	switch err := tx.QueryRowContext(ctx, `SELECT ran_at FROM maintenance WHERE task = ?`, staleDeviceTask).Scan(&ran); {
	case errors.Is(err, sql.ErrNoRows):
	case err != nil:
		return 0, fmt.Errorf("read device cleanup time: %w", err)
	default:
		// A stored time in the future is a clock that moved back: wait for it rather than run early.
		if last, err := time.Parse(time.RFC3339Nano, ran); err == nil && now.Sub(last) < staleDeviceInterval {
			return 0, nil
		}
	}
	rows, err := tx.QueryContext(ctx, `
        SELECT d.id, d.created_at, d.last_seen_at,
               EXISTS(SELECT 1 FROM integration_tokens t WHERE t.device_id = d.id)
        FROM devices d`)
	if err != nil {
		return 0, fmt.Errorf("read devices for cleanup: %w", err)
	}
	var stale []string
	var newest time.Time
	for rows.Next() {
		var id, created string
		var seen sql.NullString
		var issuedToken bool
		if err := rows.Scan(&id, &created, &seen, &issuedToken); err != nil {
			rows.Close()
			return 0, fmt.Errorf("read device for cleanup: %w", err)
		}
		// A device never seen since last contact was recorded counts from when it joined.
		contact := created
		if seen.Valid && seen.String != "" {
			contact = seen.String
		}
		at, err := time.Parse(time.RFC3339Nano, contact)
		if err != nil {
			continue // An unreadable time is not evidence of absence.
		}
		if at.After(newest) {
			newest = at
		}
		if !issuedToken && now.Sub(at) > staleDeviceAge {
			stale = append(stale, id)
		}
	}
	if err := rows.Close(); err != nil {
		return 0, fmt.Errorf("close devices for cleanup: %w", err)
	}
	if err := rows.Err(); err != nil {
		return 0, fmt.Errorf("read devices for cleanup: %w", err)
	}
	if newest.IsZero() || now.Sub(newest) > staleDeviceInterval {
		return 0, nil // No recent contact from anyone: do not record a run either, so the check returns once the server is in use.
	}
	for _, id := range stale {
		if _, err := tx.ExecContext(ctx, `DELETE FROM devices WHERE id = ?`, id); err != nil {
			return 0, fmt.Errorf("remove stale device: %w", err)
		}
	}
	if _, err := tx.ExecContext(ctx, `
        INSERT INTO maintenance (task, ran_at) VALUES (?, ?)
        ON CONFLICT(task) DO UPDATE SET ran_at = excluded.ran_at`, staleDeviceTask, now.UTC().Format(time.RFC3339Nano)); err != nil {
		return 0, fmt.Errorf("record device cleanup: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return 0, fmt.Errorf("commit device cleanup: %w", err)
	}
	for _, id := range stale {
		s.forgetSeen(id)
	}
	return len(stale), nil
}
