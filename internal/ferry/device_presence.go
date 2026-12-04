package ferry

import (
	"context"
	"database/sql"
	"fmt"
	"sync"
	"time"
)

// lastSeenWriteInterval bounds how often one credential's last contact is written to disk. Clients poll every
// couple of seconds; the exact time stays in memory, so a restart loses at most this much of it.
const lastSeenWriteInterval = time.Minute

// devicePresence records successful authentication with a device token or an integration token.
type devicePresence struct {
	mu   sync.Mutex
	seen map[seenKey]presenceEntry
}

// seenKey names a credential by its table; both tables keep its last contact in last_seen_at.
type seenKey struct{ table, id string }

func deviceSeen(id string) seenKey      { return seenKey{"devices", id} }
func integrationSeen(id string) seenKey { return seenKey{"integration_tokens", id} }

type presenceEntry struct{ at, persisted time.Time }

// markSeen records a credential's successful authentication at now. A failed write is returned and
// retried on its next request; the in-memory time is kept either way.
func (s *Store) markSeen(ctx context.Context, id seenKey, now time.Time) error {
	s.presence.mu.Lock()
	if s.presence.seen == nil {
		s.presence.seen = make(map[seenKey]presenceEntry)
	}
	entry := s.presence.seen[id]
	if now.After(entry.at) {
		entry.at = now
	}
	persist := entry.persisted.IsZero() || now.Sub(entry.persisted) >= lastSeenWriteInterval || now.Before(entry.persisted)
	if persist {
		entry.persisted = now
	}
	s.presence.seen[id] = entry
	s.presence.mu.Unlock()
	if !persist {
		return nil
	}
	if _, err := s.db.ExecContext(ctx, `UPDATE `+id.table+` SET last_seen_at = ? WHERE id = ?`, now.UTC().Format(time.RFC3339Nano), id.id); err != nil {
		s.presence.mu.Lock()
		if current, ok := s.presence.seen[id]; ok && current.persisted.Equal(now) {
			current.persisted = time.Time{}
			s.presence.seen[id] = current
		}
		s.presence.mu.Unlock()
		return fmt.Errorf("record last seen: %w", err)
	}
	return nil
}

func (s *Store) forgetSeen(id seenKey) {
	s.presence.mu.Lock()
	delete(s.presence.seen, id)
	s.presence.mu.Unlock()
}

// lastSeen is the later of the stored and in-memory contact, or "" when neither was recorded
// (a credential not used since this server version started recording it).
func (s *Store) lastSeen(id seenKey, stored sql.NullString) (string, error) {
	var at time.Time
	if stored.Valid {
		parsed, err := time.Parse(time.RFC3339Nano, stored.String)
		if err != nil {
			return "", fmt.Errorf("stored last seen is invalid")
		}
		at = parsed
	}
	s.presence.mu.Lock()
	if entry, ok := s.presence.seen[id]; ok && entry.at.After(at) {
		at = entry.at
	}
	s.presence.mu.Unlock()
	if at.IsZero() {
		return "", nil
	}
	return at.UTC().Format(time.RFC3339Nano), nil
}

// presenceRow reads a device row followed by its stored last_seen_at.
type presenceRow struct {
	rows     rowScanner
	lastSeen *sql.NullString
}

func (r presenceRow) Scan(dest ...any) error {
	return r.rows.Scan(append(dest, r.lastSeen)...)
}
