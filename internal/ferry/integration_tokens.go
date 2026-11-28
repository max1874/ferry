package ferry

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/base64"
	"errors"
	"fmt"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf8"
)

const (
	integrationTokenPrefix  = "ferry_int_"
	integrationTokenBytes   = 32
	maxDeviceIntegrations   = 32
	maxIntegrationNameRunes = 64
)

var (
	errIntegrationLimit    = errors.New("the per-device integration token limit has been reached")
	integrationTokenInName = regexp.MustCompile(integrationTokenPrefix + `[A-Za-z0-9_-]{43}`)
)

const integrationTokensSchema = `
CREATE TABLE IF NOT EXISTS integration_tokens (
    id TEXT NOT NULL PRIMARY KEY CHECK(length(id) = 32),
    device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 64),
    scope TEXT NOT NULL CHECK(scope IN ('read', 'read_write')),
    token_hash BLOB NOT NULL UNIQUE CHECK(length(token_hash) = 32),
    last4 TEXT NOT NULL CHECK(length(last4) = 4)
);
CREATE INDEX IF NOT EXISTS integration_tokens_device ON integration_tokens(device_id);
`

// Metadata and issuance are distinct types: list queries never load a secret.
type integrationMetadata struct {
	ID    string `json:"id"`
	Name  string `json:"name"`
	Scope string `json:"scope"`
	Last4 string `json:"last4"`
}

type issuedIntegration struct {
	integrationMetadata
	Token string `json:"token"`
}

func newIntegrationToken() (string, [sha256.Size]byte, error) {
	var entropy [integrationTokenBytes]byte
	if _, err := rand.Read(entropy[:]); err != nil {
		return "", [sha256.Size]byte{}, fmt.Errorf("generate integration token: %w", err)
	}
	raw := integrationTokenPrefix + base64.RawURLEncoding.EncodeToString(entropy[:])
	return raw, sha256.Sum256([]byte(raw)), nil
}

func validIntegrationScope(scope string) bool { return scope == "read" || scope == "read_write" }

// scanDevice validates persisted owner fields and handles legacy device kinds.
// Read the scope from that same row so authentication has just one snapshot.
type integrationOwnerRow struct {
	row   *sql.Row
	scope *string
}

func (r integrationOwnerRow) Scan(dest ...any) error {
	return r.row.Scan(append(dest, r.scope)...)
}

func (s *Store) authenticateIntegration(ctx context.Context, raw string) (Device, string, error) {
	suffix, ok := strings.CutPrefix(raw, integrationTokenPrefix)
	if !ok || len(suffix) != base64.RawURLEncoding.EncodedLen(integrationTokenBytes) {
		return Device{}, "", ErrNotFound
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(suffix)
	if err != nil || len(decoded) != integrationTokenBytes {
		return Device{}, "", ErrNotFound
	}
	digest := sha256.Sum256([]byte(raw))
	row := s.db.QueryRowContext(ctx, `SELECT d.id,d.name,d.kind,d.created_at,i.scope
		FROM integration_tokens i JOIN devices d ON d.id=i.device_id WHERE i.token_hash=?`, digest[:])
	var scope string
	owner, err := scanDevice(integrationOwnerRow{row, &scope})
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, "", ErrNotFound
	}
	if err != nil {
		return Device{}, "", err
	}
	if !validIntegrationScope(scope) {
		return Device{}, "", errors.New("stored integration scope is invalid")
	}
	return owner, scope, nil
}

func (s *Store) listIntegrations(ctx context.Context, deviceID string) ([]integrationMetadata, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id,name,scope,last4 FROM integration_tokens WHERE device_id=? ORDER BY rowid`, deviceID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	entries := make([]integrationMetadata, 0)
	for rows.Next() {
		var entry integrationMetadata
		if err := rows.Scan(&entry.ID, &entry.Name, &entry.Scope, &entry.Last4); err != nil {
			return nil, err
		}
		entries = append(entries, entry)
	}
	return entries, rows.Err()
}

func (s *Store) createIntegration(ctx context.Context, deviceID, name, scope string) (issuedIntegration, error) {
	if !utf8.ValidString(name) || strings.ContainsFunc(name, unicode.IsControl) {
		return issuedIntegration{}, fmt.Errorf("%w: integration name contains invalid characters", ErrInvalid)
	}
	name = strings.TrimSpace(name)
	if name == "" || utf8.RuneCountInString(name) > maxIntegrationNameRunes {
		return issuedIntegration{}, fmt.Errorf("%w: integration name must be 1 to %d characters", ErrInvalid, maxIntegrationNameRunes)
	}
	if integrationTokenInName.MatchString(name) {
		return issuedIntegration{}, fmt.Errorf("%w: integration names cannot contain an integration token", ErrInvalid)
	}
	if !validIntegrationScope(scope) {
		return issuedIntegration{}, fmt.Errorf("%w: integration scope must be read or read_write", ErrInvalid)
	}
	id, err := newID()
	if err != nil {
		return issuedIntegration{}, err
	}
	raw, digest, err := newIntegrationToken()
	if err != nil {
		return issuedIntegration{}, err
	}
	entry := integrationMetadata{ID: id, Name: name, Scope: scope, Last4: raw[len(raw)-4:]}
	// Check both owner liveness and the cap inside the insert, under SQLite's
	// writer lock. Concurrent creators cannot both claim the last slot.
	result, err := s.db.ExecContext(ctx, `INSERT INTO integration_tokens(id,device_id,name,scope,token_hash,last4)
		SELECT ?,d.id,?,?,?,? FROM devices d WHERE d.id=? AND
		(SELECT COUNT(*) FROM integration_tokens i WHERE i.device_id=d.id) < ?`,
		id, name, scope, digest[:], entry.Last4, deviceID, maxDeviceIntegrations)
	if err != nil {
		return issuedIntegration{}, err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return issuedIntegration{}, err
	}
	if n == 0 {
		live, err := s.DeviceExists(ctx, deviceID)
		if err != nil {
			return issuedIntegration{}, err
		}
		if !live {
			return issuedIntegration{}, ErrUnauthorized
		}
		return issuedIntegration{}, errIntegrationLimit
	}
	return issuedIntegration{entry, raw}, nil
}

func (s *Store) regenerateIntegration(ctx context.Context, deviceID, id string) (issuedIntegration, error) {
	if !validID(id) {
		return issuedIntegration{}, ErrNotFound
	}
	raw, digest, err := newIntegrationToken()
	if err != nil {
		return issuedIntegration{}, err
	}
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return issuedIntegration{}, err
	}
	defer tx.Rollback()
	entry := integrationMetadata{ID: id, Last4: raw[len(raw)-4:]}
	err = tx.QueryRowContext(ctx, `UPDATE integration_tokens SET token_hash=?,last4=?
		WHERE device_id=? AND id=? RETURNING name,scope`, digest[:], entry.Last4, deviceID, id).Scan(&entry.Name, &entry.Scope)
	if errors.Is(err, sql.ErrNoRows) {
		return issuedIntegration{}, ErrNotFound
	}
	if err != nil {
		return issuedIntegration{}, err
	}
	if err := tx.Commit(); err != nil {
		return issuedIntegration{}, err
	}
	return issuedIntegration{entry, raw}, nil
}

func (s *Store) revokeIntegration(ctx context.Context, deviceID, id string) error {
	if !validID(id) {
		return ErrNotFound
	}
	result, err := s.db.ExecContext(ctx, `DELETE FROM integration_tokens WHERE device_id=? AND id=?`, deviceID, id)
	if err != nil {
		return err
	}
	deleted, err := result.RowsAffected()
	if err == nil && deleted == 0 {
		return ErrNotFound
	}
	return err
}
