package ferry

import (
	"context"
	"crypto/hmac"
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
	aiBridgeScope           = "ai_bridge"
)

var (
	errBridgeExists        = errors.New("this timeline already has a connector credential")
	errIntegrationLimit    = errors.New("the per-device integration token limit has been reached")
	integrationTokenInName = regexp.MustCompile(integrationTokenPrefix + `[A-Za-z0-9_-]{43}`)
)

const integrationTokensSchema = `
CREATE TABLE IF NOT EXISTS integration_tokens (
    id TEXT NOT NULL PRIMARY KEY CHECK(length(id) = 32),
    device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
    name TEXT NOT NULL CHECK(length(name) BETWEEN 1 AND 64),
    scope TEXT NOT NULL CHECK(scope IN ('read', 'read_write','ai_bridge')),
    token_hash BLOB NOT NULL UNIQUE CHECK(length(token_hash) = 32),
    last4 TEXT NOT NULL CHECK(length(last4) = 4),
    last_seen_at TEXT,
    timeline_id TEXT,
    CHECK ((scope='ai_bridge' AND timeline_id IS NOT NULL AND length(timeline_id)=32 AND timeline_id NOT GLOB '*[^0-9a-f]*')
        OR (scope!='ai_bridge' AND timeline_id IS NULL))
);`

// Metadata and issuance are distinct types: list queries never load a secret.
type integrationMetadata struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	Scope      string `json:"scope"`
	Last4      string `json:"last4"`
	TimelineID string `json:"timeline_id,omitempty"`
}

// Every device lists every token, with the device that issued it, so any of them can revoke it.
type listedIntegration struct {
	integrationMetadata
	DeviceID   string `json:"device_id"`
	DeviceName string `json:"device_name"`
	LastUsedAt string `json:"last_used_at,omitempty"`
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

func validIntegrationScope(scope string) bool {
	return scope == "read" || scope == "read_write" || scope == aiBridgeScope
}

// An integration carries its scope, never the owner device's management authority.
type integrationContextKey struct{}
type integrationCredential struct {
	id, scope string
	digest    [sha256.Size]byte
}

type integrationOwnerRow struct {
	row        *sql.Row
	credential *integrationCredential
}

func (r integrationOwnerRow) Scan(dest ...any) error {
	return r.row.Scan(append(dest, &r.credential.id, &r.credential.scope)...)
}

func (s *Store) integrationLogin(ctx context.Context, raw string) (Device, integrationCredential, error) {
	suffix, ok := strings.CutPrefix(raw, integrationTokenPrefix)
	if !ok || len(suffix) != base64.RawURLEncoding.EncodedLen(integrationTokenBytes) {
		return Device{}, integrationCredential{}, ErrNotFound
	}
	decoded, err := base64.RawURLEncoding.Strict().DecodeString(suffix)
	if err != nil || len(decoded) != integrationTokenBytes {
		return Device{}, integrationCredential{}, ErrNotFound
	}
	legacy := sha256.Sum256([]byte(raw))
	bridge := s.bridgeDigest(raw)
	row := s.db.QueryRowContext(ctx, `SELECT d.id,d.name,d.kind,d.created_at,i.id,i.scope
		FROM integration_tokens i JOIN devices d ON d.id=i.device_id
		WHERE (i.token_hash=? AND i.scope!='ai_bridge') OR (i.token_hash=? AND i.scope='ai_bridge')`, legacy[:], bridge[:])
	var credential integrationCredential
	owner, err := scanDevice(integrationOwnerRow{row, &credential})
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, integrationCredential{}, ErrNotFound
	}
	if err != nil {
		return Device{}, integrationCredential{}, err
	}
	if !validIntegrationScope(credential.scope) {
		return Device{}, integrationCredential{}, errors.New("stored integration scope is invalid")
	}
	credential.digest = legacy
	if credential.scope == aiBridgeScope {
		credential.digest = bridge
	}
	return owner, credential, nil
}

func (s *Store) authenticateIntegration(ctx context.Context, raw string) (Device, string, error) {
	d, cred, err := s.integrationLogin(ctx, raw)
	return d, cred.scope, err
}

func (s *Store) listIntegrations(ctx context.Context) ([]listedIntegration, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT i.id,i.name,i.scope,i.last4,d.id,COALESCE(NULLIF(n.name,''),d.name),i.last_seen_at,coalesce(i.timeline_id,'')
		FROM integration_tokens i JOIN devices d ON d.id=i.device_id LEFT JOIN device_names n ON n.device_id=d.id
		ORDER BY i.rowid`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	entries := make([]listedIntegration, 0)
	for rows.Next() {
		var entry listedIntegration
		var stored sql.NullString
		if err := rows.Scan(&entry.ID, &entry.Name, &entry.Scope, &entry.Last4, &entry.DeviceID, &entry.DeviceName, &stored, &entry.TimelineID); err != nil {
			return nil, err
		}
		if entry.LastUsedAt, err = s.lastSeen(integrationSeen(entry.ID), stored); err != nil {
			return nil, err
		}
		entries = append(entries, entry)
	}
	return entries, rows.Err()
}

func (s *Store) createIntegration(ctx context.Context, deviceID, name, scope string) (issuedIntegration, error) {
	return s.issueIntegration(ctx, deviceID, name, scope, "")
}

func (s *Store) issueIntegration(ctx context.Context, deviceID, name, scope, timeline string) (issuedIntegration, error) {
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
	if !validIntegrationScope(scope) || (scope == aiBridgeScope && !validID(timeline)) || (scope != aiBridgeScope && timeline != "") {
		return issuedIntegration{}, fmt.Errorf("%w: expected a supported scope and a managed timeline ID only for ai_bridge", ErrInvalid)
	}
	id, err := newID()
	if err != nil {
		return issuedIntegration{}, err
	}
	raw, digest, err := newIntegrationToken()
	if err != nil {
		return issuedIntegration{}, err
	}
	entry := integrationMetadata{ID: id, Name: name, Scope: scope, Last4: raw[len(raw)-4:], TimelineID: timeline}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return issuedIntegration{}, err
	}
	defer tx.Rollback()
	if scope == aiBridgeScope {
		if err := s.requireBridgeIssuer(ctx, tx, deviceID, timeline); err != nil {
			return issuedIntegration{}, err
		}
		var taken bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM integration_tokens WHERE scope='ai_bridge' AND timeline_id=?)`, timeline).Scan(&taken); err != nil {
			return issuedIntegration{}, err
		}
		if taken {
			return issuedIntegration{}, errBridgeExists
		}
		digest = s.bridgeDigest(raw)
	} else if err := requireCatalogWriter(ctx, tx, deviceID); err != nil {
		return issuedIntegration{}, err
	}
	result, err := tx.ExecContext(ctx, `INSERT INTO integration_tokens(id,device_id,name,scope,token_hash,last4,timeline_id)
		SELECT ?,?,?,?,?,?,NULLIF(?,'') WHERE (SELECT COUNT(*) FROM integration_tokens WHERE device_id=?) < ?`,
		id, deviceID, name, scope, digest[:], entry.Last4, timeline, deviceID, maxDeviceIntegrations)
	if err != nil {
		return issuedIntegration{}, err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return issuedIntegration{}, err
	}
	if n == 0 {
		return issuedIntegration{}, errIntegrationLimit
	}
	if err := tx.Commit(); err != nil {
		return issuedIntegration{}, err
	}
	return issuedIntegration{entry, raw}, nil
}

func ownedIntegration(ctx context.Context, tx *sql.Tx, deviceID, id string) (integrationMetadata, error) {
	entry := integrationMetadata{ID: id}
	err := tx.QueryRowContext(ctx, `SELECT name,scope,coalesce(timeline_id,'') FROM integration_tokens WHERE device_id=? AND id=?`, deviceID, id).Scan(&entry.Name, &entry.Scope, &entry.TimelineID)
	if errors.Is(err, sql.ErrNoRows) {
		return integrationMetadata{}, ErrNotFound
	}
	return entry, err
}

func (s *Store) regenerateIntegration(ctx context.Context, deviceID, id string) (issuedIntegration, error) {
	if !validID(id) {
		return issuedIntegration{}, ErrNotFound
	}
	raw, digest, err := newIntegrationToken()
	if err != nil {
		return issuedIntegration{}, err
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return issuedIntegration{}, err
	}
	defer tx.Rollback()
	entry, err := ownedIntegration(ctx, tx, deviceID, id)
	if err != nil {
		return issuedIntegration{}, err
	}
	if entry.Scope == aiBridgeScope {
		if err := s.requireBridgeIssuer(ctx, tx, deviceID, entry.TimelineID); err != nil {
			return issuedIntegration{}, err
		}
		digest = s.bridgeDigest(raw)
	}
	entry.Last4 = raw[len(raw)-4:]
	if _, err := tx.ExecContext(ctx, `UPDATE integration_tokens SET token_hash=?,last4=?,last_seen_at=NULL WHERE device_id=? AND id=?`, digest[:], entry.Last4, deviceID, id); err != nil {
		return issuedIntegration{}, err
	}
	if err := tx.Commit(); err != nil {
		return issuedIntegration{}, err
	}
	s.forgetSeen(integrationSeen(id)) // last use belonged to the old secret
	return issuedIntegration{entry, raw}, nil
}

// Any device may revoke any token (decided by Max, 2026-12-04); only the issuing device regenerates one,
// because a regenerated secret is shown once, to whoever asked for it.
func (s *Store) revokeIntegration(ctx context.Context, id string) error {
	if !validID(id) {
		return ErrNotFound
	}
	tx, err := s.beginCatalogWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	result, err := tx.ExecContext(ctx, `DELETE FROM integration_tokens WHERE id=?`, id)
	if err != nil {
		return err
	}
	n, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		return ErrNotFound
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	s.forgetSeen(integrationSeen(id))
	return nil
}

func (s *Store) bridgeDigest(raw string) [sha256.Size]byte {
	mac := hmac.New(sha256.New, s.aiTokenKey)
	mac.Write([]byte(raw))
	var digest [sha256.Size]byte
	mac.Sum(digest[:0])
	return digest
}
