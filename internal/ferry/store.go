package ferry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"time"

	"modernc.org/sqlite"
	sqlite3 "modernc.org/sqlite/lib"
)

const schema = `
CREATE TABLE IF NOT EXISTS messages (
    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
    id TEXT NOT NULL UNIQUE CHECK(length(id) = 32),
    kind TEXT NOT NULL CHECK(kind IN ('text', 'file')),
    sender_name TEXT NOT NULL,
    sender_kind TEXT CHECK(sender_kind IN ('iphone', 'ipad', 'mac', 'android', 'windows', 'browser')),
    sender_device_id TEXT CHECK(sender_device_id IS NULL OR length(sender_device_id) = 32),
    text_body TEXT,
    file_name TEXT,
    media_type TEXT,
    file_size INTEGER,
    blob_name TEXT UNIQUE,
    created_at TEXT NOT NULL,
    CHECK (
        (kind = 'text' AND text_body IS NOT NULL AND file_name IS NULL AND media_type IS NULL AND file_size IS NULL AND blob_name IS NULL)
        OR
        (kind = 'file' AND text_body IS NULL AND file_name IS NOT NULL AND media_type IS NOT NULL AND file_size IS NOT NULL AND file_size >= 0 AND blob_name IS NOT NULL)
    )
);
CREATE INDEX IF NOT EXISTS messages_created_at ON messages(created_at);
CREATE TABLE IF NOT EXISTS retractions (
    message_id TEXT PRIMARY KEY CHECK(length(message_id) = 32),
    sequence INTEGER UNIQUE CHECK(sequence > 0)
);
CREATE TABLE IF NOT EXISTS devices (
    id TEXT PRIMARY KEY CHECK(length(id) = 32),
    name TEXT NOT NULL,
    kind TEXT CHECK(kind IN ('iphone', 'ipad', 'mac', 'android', 'windows', 'browser')),
    token_hash BLOB NOT NULL UNIQUE CHECK(length(token_hash) = 32),
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS access_settings (
    singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
    salt BLOB NOT NULL CHECK(length(salt) = 16),
    verifier BLOB NOT NULL CHECK(length(verifier) = 32),
    iterations INTEGER NOT NULL CHECK(iterations > 0)
);
`

type Store struct {
	presence   devicePresence
	db         *sql.DB
	blobsDir   string
	rendering  chan struct{}
	aiTokenKey []byte // keyed connector fingerprints, persisted across restarts
}

func OpenStore(ctx context.Context, dataDir string) (*Store, error) {
	if dataDir == "" {
		return nil, fmt.Errorf("data directory is required")
	}
	if err := os.MkdirAll(dataDir, 0o700); err != nil {
		return nil, fmt.Errorf("create data directory: %w", err)
	}
	blobsDir := filepath.Join(dataDir, "blobs")
	if err := os.MkdirAll(blobsDir, 0o700); err != nil {
		return nil, fmt.Errorf("create blob directory: %w", err)
	}

	dbPath := filepath.Join(dataDir, "ferry.db")
	if err := cleanupOrphanBlobs(ctx, dbPath, blobsDir); err != nil {
		return nil, fmt.Errorf("recover uploads: %w", err)
	}
	// Per-connection settings go in the DSN so a connection the pool replaces keeps them;
	// the profile tables rely on ON DELETE CASCADE.
	db, err := sql.Open("sqlite", dbPath+"?_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)")
	if err != nil {
		return nil, fmt.Errorf("open database: %w", err)
	}
	db.SetMaxOpenConns(1)

	store := &Store{db: db, blobsDir: blobsDir, rendering: make(chan struct{}, 1)}
	if err := store.initialize(ctx); err != nil {
		db.Close()
		return nil, err
	}
	if err := store.cleanupAIArtifacts(ctx, ""); err != nil {
		db.Close()
		return nil, err
	}
	if err := store.cleanupRetractions(ctx); err != nil {
		db.Close()
		return nil, err
	}
	if err := store.adoptImagePreviews(ctx, time.Now()); err != nil {
		db.Close()
		return nil, err
	}
	return store, nil
}

// A crash can leave the final file on disk before its message is committed,
// or a preview half written or rendered while its message was recalled.
func cleanupOrphanBlobs(ctx context.Context, dbPath, blobsDir string) error {
	entries, err := os.ReadDir(blobsDir)
	if err != nil {
		return err
	}
	candidates := make(map[string]string)
	for _, entry := range entries {
		if id, ok := blobOwner(entry.Name()); ok && entry.Type().IsRegular() {
			candidates[entry.Name()] = id
		}
	}
	if len(candidates) == 0 {
		return nil
	}
	if _, err := os.Stat(dbPath); err != nil {
		return err
	}
	// An open WAL database holds a shared lock even between transactions. Skip the
	// sweep when another server is live: its unfinished upload has no message yet.
	// A separate connection releases exclusive locking mode before normal service.
	db, err := sql.Open("sqlite", dbPath)
	if err != nil {
		return err
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	if _, err := db.ExecContext(ctx, "PRAGMA locking_mode=EXCLUSIVE"); err != nil {
		return err
	}
	if _, err := db.ExecContext(ctx, "BEGIN EXCLUSIVE"); err != nil {
		var sqliteErr *sqlite.Error
		if errors.As(err, &sqliteErr) && sqliteErr.Code()&0xff == sqlite3.SQLITE_BUSY {
			return nil
		}
		return err
	}
	defer db.ExecContext(context.Background(), "ROLLBACK")
	// Read every reference before unlinking anything. A missing or unreadable
	// messages table must never make a populated blob directory appear unreferenced.
	rows, err := db.QueryContext(ctx, "SELECT blob_name FROM messages WHERE blob_name IS NOT NULL")
	if err != nil {
		return err
	}
	defer rows.Close()
	referenced := make(map[string]bool)
	for rows.Next() {
		var name string
		if err := rows.Scan(&name); err != nil {
			return err
		}
		referenced[name] = true
	}
	if err := rows.Err(); err != nil {
		return err
	}
	for name, id := range candidates {
		// No render is running before the Server serves, so a .part never finishes.
		if referenced[id+".blob"] && filepath.Ext(name) != ".part" {
			continue
		}
		if err := os.Remove(filepath.Join(blobsDir, name)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return err
		}
	}
	return nil
}

func (s *Store) initialize(ctx context.Context) error {
	statements := []string{
		"PRAGMA journal_mode = WAL",
		schema,
		fileLimitSchema,
		imageLimitSchema,
		imagePreviewSchema,
		linkPreviewSettingSchema,
		deviceNamesSchema,
		devicePhotosSchema,
		editsSchema,
		previewDismissalSchema,
		textHistorySchema,
		favoritesSchema,
		integrationTokensSchema,
		maintenanceSchema,
		messageSendsSchema,
	}
	for _, statement := range statements {
		if _, err := s.db.ExecContext(ctx, statement); err != nil {
			return fmt.Errorf("initialize database: %w", err)
		}
	}
	if err := s.migrateSchemaColumns(ctx); err != nil {
		return err
	}
	if err := s.recordContactSince(ctx); err != nil {
		return fmt.Errorf("record device contact start: %w", err)
	}
	return nil
}

func (s *Store) migrateSchemaColumns(ctx context.Context) error {
	transaction, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("begin schema migration: %w", err)
	}
	defer transaction.Rollback()
	columns := []struct {
		table, name, statement string
	}{
		{"messages", "file_presentation", "ALTER TABLE messages ADD COLUMN file_presentation TEXT CHECK(file_presentation IS NULL OR (kind = 'file' AND file_presentation IN ('image', 'file')))"},
		{"messages", "expires_at", "ALTER TABLE messages ADD COLUMN expires_at TEXT CHECK(expires_at IS NULL OR length(expires_at) = 20)"},
		{"messages", "timeline_id", "ALTER TABLE messages ADD COLUMN timeline_id TEXT NOT NULL DEFAULT 'default'"},
		{"retractions", "timeline_id", "ALTER TABLE retractions ADD COLUMN timeline_id TEXT NOT NULL DEFAULT 'default'"},
		{"messages", "batch_id", "ALTER TABLE messages ADD COLUMN batch_id TEXT CHECK(batch_id IS NULL OR (kind = 'file' AND length(batch_id) = 32 AND batch_id NOT GLOB '*[^0-9a-f]*'))"},
		{"devices", "last_seen_at", "ALTER TABLE devices ADD COLUMN last_seen_at TEXT"},
		{"integration_tokens", "last_seen_at", "ALTER TABLE integration_tokens ADD COLUMN last_seen_at TEXT"},
		{"devices", "kind", "ALTER TABLE devices ADD COLUMN kind TEXT CHECK(kind IN ('iphone', 'ipad', 'mac', 'android', 'windows', 'browser'))"},
		{"messages", "sender_kind", "ALTER TABLE messages ADD COLUMN sender_kind TEXT CHECK(sender_kind IN ('iphone', 'ipad', 'mac', 'android', 'windows', 'browser'))"},
		{"messages", "sender_device_id", "ALTER TABLE messages ADD COLUMN sender_device_id TEXT CHECK(sender_device_id IS NULL OR length(sender_device_id) = 32)"},
		{"message_edits", "editor_device_id", "ALTER TABLE message_edits ADD COLUMN editor_device_id TEXT CHECK(editor_device_id IS NULL OR length(editor_device_id) = 32)"},
	}
	for _, column := range columns {
		exists, err := columnExists(ctx, transaction, column.table, column.name)
		if err != nil {
			return err
		}
		if !exists {
			if _, err := transaction.ExecContext(ctx, column.statement); err != nil {
				return fmt.Errorf("add %s.%s: %w", column.table, column.name, err)
			}
		}
	}
	if err := migrateTimelines(ctx, transaction); err != nil {
		return err
	}
	if err := migrateMessageCleanup(ctx, transaction); err != nil {
		return err
	}
	if err := migrateTags(ctx, transaction); err != nil {
		return err
	}
	if err := migrateReplies(ctx, transaction); err != nil {
		return err
	}
	key, err := migrateAISchema(ctx, transaction)
	if err != nil {
		return fmt.Errorf("initialize command infrastructure: %w", err)
	}
	if err := transaction.Commit(); err != nil {
		return fmt.Errorf("commit schema migration: %w", err)
	}
	s.aiTokenKey = key
	return nil
}

func columnExists(ctx context.Context, transaction *sql.Tx, table, column string) (bool, error) {
	rows, err := transaction.QueryContext(ctx, "PRAGMA table_info("+table+")")
	if err != nil {
		return false, fmt.Errorf("inspect %s columns: %w", table, err)
	}
	defer rows.Close()
	for rows.Next() {
		var id, notNull, primaryKey int
		var name, dataType string
		var defaultValue any
		if err := rows.Scan(&id, &name, &dataType, &notNull, &defaultValue, &primaryKey); err != nil {
			return false, fmt.Errorf("scan %s columns: %w", table, err)
		}
		if name == column {
			return true, nil
		}
	}
	if err := rows.Err(); err != nil {
		return false, fmt.Errorf("iterate %s columns: %w", table, err)
	}
	return false, nil
}

func (s *Store) Close() error {
	return s.db.Close()
}

func (s *Store) AccessPassword(ctx context.Context) (*AccessPasswordVerifier, error) {
	var salt, hash []byte
	var iterations int
	err := s.db.QueryRowContext(ctx, `
        SELECT salt, verifier, iterations FROM access_settings WHERE singleton = 1
    `).Scan(&salt, &hash, &iterations)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, fmt.Errorf("read access password: %w", err)
	}
	if len(salt) != accessPasswordSaltBytes || len(hash) != accessPasswordHashBytes || iterations <= 0 {
		return nil, fmt.Errorf("stored access password is invalid")
	}
	return &AccessPasswordVerifier{Salt: salt, Hash: hash, Iterations: iterations}, nil
}

func (s *Store) SetAccessPassword(ctx context.Context, verifier *AccessPasswordVerifier) error {
	return s.setAccessPassword(ctx, "", verifier)
}

func (s *Store) SetAccessPasswordForDevice(ctx context.Context, requesterID string, verifier *AccessPasswordVerifier) error {
	if !validID(requesterID) {
		return ErrUnauthorized
	}
	return s.setAccessPassword(ctx, requesterID, verifier)
}

func (s *Store) setAccessPassword(ctx context.Context, requesterID string, verifier *AccessPasswordVerifier) error {
	transaction, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("begin access password update: %w", err)
	}
	defer transaction.Rollback()
	if requesterID != "" {
		var exists int
		if err := transaction.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)", requesterID).Scan(&exists); err != nil {
			return fmt.Errorf("check access password requester: %w", err)
		}
		if exists == 0 {
			return ErrUnauthorized
		}
	}
	if verifier == nil {
		if _, err := transaction.ExecContext(ctx, "DELETE FROM access_settings WHERE singleton = 1"); err != nil {
			return fmt.Errorf("disable access password: %w", err)
		}
		return transaction.Commit()
	}
	if len(verifier.Salt) != accessPasswordSaltBytes || len(verifier.Hash) != accessPasswordHashBytes || verifier.Iterations <= 0 {
		return fmt.Errorf("access password verifier is invalid")
	}
	_, err = transaction.ExecContext(ctx, `
        INSERT INTO access_settings (singleton, salt, verifier, iterations)
        VALUES (1, ?, ?, ?)
        ON CONFLICT(singleton) DO UPDATE SET
            salt = excluded.salt,
            verifier = excluded.verifier,
            iterations = excluded.iterations
    `, verifier.Salt, verifier.Hash, verifier.Iterations)
	if err != nil {
		return fmt.Errorf("save access password: %w", err)
	}
	if err := transaction.Commit(); err != nil {
		return fmt.Errorf("commit access password: %w", err)
	}
	return nil
}

func (s *Store) DeviceCount(ctx context.Context) (int, error) {
	var count int
	if err := s.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM devices").Scan(&count); err != nil {
		return 0, fmt.Errorf("count devices: %w", err)
	}
	return count, nil
}

func (s *Store) CreateDevice(ctx context.Context, name string, tokenHash [32]byte) (Device, error) {
	return s.createDevice(ctx, name, "", tokenHash, "")
}

func (s *Store) CreateDeviceWithKind(ctx context.Context, name string, kind DeviceKind, tokenHash [32]byte) (Device, error) {
	return s.createDevice(ctx, name, kind, tokenHash, "")
}

func (s *Store) CreateDeviceForIssuer(ctx context.Context, name string, tokenHash [32]byte, issuerID string) (Device, error) {
	if !validID(issuerID) {
		return Device{}, ErrNotFound
	}
	return s.createDevice(ctx, name, "", tokenHash, issuerID)
}

func (s *Store) createDevice(ctx context.Context, name string, kind DeviceKind, tokenHash [32]byte, issuerID string) (Device, error) {
	name, err := normalizeSenderName(name)
	if err != nil {
		return Device{}, err
	}
	kind, err = normalizeDeviceKind(string(kind), name)
	if err != nil {
		return Device{}, err
	}
	id, err := newID()
	if err != nil {
		return Device{}, err
	}
	createdAt := time.Now().UTC().Format(time.RFC3339Nano)
	query := `INSERT INTO devices (id, name, kind, token_hash, created_at) VALUES (?, ?, ?, ?, ?)`
	arguments := []any{id, name, kind, tokenHash[:], createdAt}
	if issuerID != "" {
		query = `
            INSERT INTO devices (id, name, kind, token_hash, created_at)
            SELECT ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM devices WHERE id = ?)
        `
		arguments = append(arguments, issuerID)
	}
	result, err := s.db.ExecContext(ctx, query, arguments...)
	if err != nil {
		return Device{}, fmt.Errorf("insert device: %w", err)
	}
	inserted, err := result.RowsAffected()
	if err != nil {
		return Device{}, fmt.Errorf("read device insert result: %w", err)
	}
	if inserted != 1 {
		return Device{}, ErrNotFound
	}
	return Device{ID: id, Name: name, Kind: kind, CreatedAt: createdAt}, nil
}

func (s *Store) DeviceExists(ctx context.Context, id string) (bool, error) {
	if !validID(id) {
		return false, nil
	}
	var exists int
	if err := s.db.QueryRowContext(ctx, "SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?)", id).Scan(&exists); err != nil {
		return false, fmt.Errorf("check device: %w", err)
	}
	return exists == 1, nil
}

func (s *Store) AuthenticateDevice(ctx context.Context, tokenHash [32]byte) (Device, error) {
	row := s.db.QueryRowContext(ctx, `
        SELECT id, name, kind, created_at FROM devices WHERE token_hash = ?
    `, tokenHash[:])
	device, err := scanDevice(row)
	if errors.Is(err, sql.ErrNoRows) {
		return Device{}, ErrNotFound
	}
	return device, err
}

func (s *Store) ListDevices(ctx context.Context) ([]ListedDevice, error) {
	rows, err := s.db.QueryContext(ctx, `
        SELECT d.id, d.name, d.kind, d.created_at,
        COALESCE(p.revision, ''), COALESCE(n.name, ''), d.last_seen_at
        FROM devices d LEFT JOIN device_photos p ON p.device_id = d.id
        LEFT JOIN device_names n ON n.device_id = d.id ORDER BY d.created_at, d.id
    `)
	if err != nil {
		return nil, fmt.Errorf("query devices: %w", err)
	}
	defer rows.Close()
	devices := make([]ListedDevice, 0)
	for rows.Next() {
		var photo, name string
		var storedSeen sql.NullString
		device, err := scanDevice(profileRow{presenceRow{rows, &storedSeen}, &photo, &name})
		if err != nil {
			return nil, err
		}
		seen, err := s.lastSeen(deviceSeen(device.ID), storedSeen)
		if err != nil {
			return nil, err
		}
		devices = append(devices, ListedDevice{Device: device, Photo: photo, DisplayName: name, LastSeenAt: seen})
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate devices: %w", err)
	}
	return devices, nil
}

func (s *Store) DeleteDevice(ctx context.Context, requesterID, id string) error {
	if !validID(requesterID) || !validID(id) {
		return ErrNotFound
	}
	result, err := s.db.ExecContext(ctx, `
        DELETE FROM devices
        WHERE id = ? AND id <> ? AND (SELECT COUNT(*) FROM devices) > 1
          AND EXISTS (SELECT 1 FROM devices WHERE id = ?)
	`, id, requesterID, requesterID)
	if err != nil {
		return fmt.Errorf("delete device: %w", err)
	}
	deleted, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("read delete result: %w", err)
	}
	if deleted != 1 {
		var targetExists, requesterExists int
		if err := s.db.QueryRowContext(ctx, `
            SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?),
                   EXISTS(SELECT 1 FROM devices WHERE id = ?)
        `, id, requesterID).Scan(&targetExists, &requesterExists); err != nil {
			return fmt.Errorf("check device after delete: %w", err)
		}
		if requesterExists == 0 {
			return ErrUnauthorized
		}
		if targetExists == 0 {
			return ErrNotFound
		}
		return ErrInvalid
	}
	s.forgetSeen(deviceSeen(id))
	return nil
}

func scanDevice(row rowScanner) (Device, error) {
	var device Device
	var storedKind sql.NullString
	if err := row.Scan(&device.ID, &device.Name, &storedKind, &device.CreatedAt); err != nil {
		return Device{}, err
	}
	if !validID(device.ID) {
		return Device{}, fmt.Errorf("stored device id is invalid")
	}
	name, err := normalizeSenderName(device.Name)
	if err != nil || name != device.Name {
		return Device{}, fmt.Errorf("stored device name is invalid")
	}
	device.Kind, err = normalizeDeviceKind(storedKind.String, device.Name)
	if err != nil || storedKind.Valid && string(device.Kind) != storedKind.String {
		return Device{}, fmt.Errorf("stored device kind is invalid")
	}
	createdAt, err := time.Parse(time.RFC3339Nano, device.CreatedAt)
	if err != nil || createdAt.UTC().Format(time.RFC3339Nano) != device.CreatedAt {
		return Device{}, fmt.Errorf("stored device timestamp is not canonical UTC RFC 3339")
	}
	return device, nil
}

func (s *Store) CreateText(ctx context.Context, senderName, text string) (Message, error) {
	return s.createText(ctx, "", senderName, inferDeviceKind(senderName), text, 0, replyTarget{})
}

func (s *Store) CreateTextForDevice(ctx context.Context, device Device, text string) (Message, error) {
	return s.createTextForDevice(ctx, device, text, 0)
}

// expiresIn is zero or validated seconds; the message then expires that long after creation.
func (s *Store) createTextForDevice(ctx context.Context, device Device, text string, expiresIn int64) (Message, error) {
	return s.createReplyForDevice(ctx, device, text, expiresIn, replyTarget{})
}

// reply.ID is empty or the ID of a live message in the same timeline; with
// reply.Group, a file whose batch still has at least two live files.
func (s *Store) createReplyForDevice(ctx context.Context, device Device, text string, expiresIn int64, reply replyTarget) (Message, error) {
	if !validID(device.ID) || !validDeviceKind(device.Kind) {
		return Message{}, ErrUnauthorized
	}
	return s.createText(ctx, device.ID, device.Name, device.Kind, text, expiresIn, reply)
}

func (s *Store) createText(ctx context.Context, requesterID, senderName string, senderKind DeviceKind, text string, expiresIn int64, reply replyTarget) (Message, error) {
	if reply.ID != "" && !validID(reply.ID) || reply.Group && reply.ID == "" {
		return Message{}, fmt.Errorf("%w: reply_to must be a message id", ErrInvalid)
	}
	senderName, err := normalizeSenderName(senderName)
	if err != nil {
		return Message{}, err
	}
	if err := validateText(text); err != nil {
		return Message{}, err
	}
	if !validDeviceKind(senderKind) {
		return Message{}, fmt.Errorf("%w: invalid sender kind", ErrInvalid)
	}
	if expiresIn != 0 && !validCleanupSeconds(expiresIn) {
		return Message{}, fmt.Errorf("%w: invalid expiry", ErrInvalid)
	}
	id, err := newID()
	if err != nil {
		return Message{}, err
	}
	created := time.Now().UTC()
	createdAt := created.Format(time.RFC3339Nano)
	expiresAt := expiresAtFor(created, expiresIn)
	sequence, err := s.insertMessage(ctx, `
		INSERT INTO messages (timeline_id, id, kind, sender_name, sender_kind, sender_device_id, text_body, created_at, expires_at, reply_to_id, reply_to_group)
		SELECT t.id, ?, 'text', ?, ?, NULLIF(?, ''), ?, ?, NULLIF(?, ''), NULLIF(?, ''), ?`,
		[]any{id, senderName, senderKind, requesterID, text, createdAt, expiresAt, reply.ID, reply.Group}, requesterID, senderName, senderKind, reply, nil)
	if err != nil {
		if errors.Is(err, errReplyUnavailable) {
			return Message{}, err
		}
		return Message{}, fmt.Errorf("insert text message: %w", err)
	}
	if reply.ID != "" {
		return s.messageByID(ctx, id)
	}
	return Message{
		ID:             id,
		Sequence:       sequence,
		Kind:           KindText,
		SenderName:     senderName,
		SenderKind:     senderKind,
		SenderDeviceID: requesterID,
		CreatedAt:      createdAt,
		Text:           &text,
		ExpiresAt:      expiresAt,
	}, nil
}

func (s *Store) CreateFile(ctx context.Context, senderName, fileName, mediaType string, source io.Reader) (Message, error) {
	limit, err := s.maxFileBytes(ctx)
	if err != nil {
		return Message{}, err
	}
	return s.createFile(ctx, "", senderName, inferDeviceKind(senderName), fileName, mediaType, "", 0, limit, uploadBlob(source, limit))
}

func (s *Store) CreateFileForDevice(ctx context.Context, device Device, fileName, mediaType string, source io.Reader) (Message, error) {
	limit, err := s.maxFileBytes(ctx)
	if err != nil {
		return Message{}, err
	}
	return s.createFileForDevice(ctx, device, fileName, mediaType, limit, uploadBlob(source, limit))
}

func (s *Store) createFileForDevice(ctx context.Context, device Device, fileName, mediaType string, limit int64, materialize blobMaterializer) (Message, error) {
	if !validID(device.ID) || !validDeviceKind(device.Kind) {
		return Message{}, ErrUnauthorized
	}
	return s.createFile(ctx, device.ID, device.Name, device.Kind, fileName, mediaType, "", 0, limit, materialize)
}

func (s *Store) createBatchFileForDevice(ctx context.Context, device Device, fileName, mediaType, clientBatch string, limit int64, source io.Reader) (Message, error) {
	return s.createExpiringBatchFile(ctx, device, fileName, mediaType, clientBatch, 0, limit, source)
}

func (s *Store) createExpiringBatchFile(ctx context.Context, device Device, fileName, mediaType, clientBatch string, expiresIn, limit int64, source io.Reader) (Message, error) {
	if !validID(device.ID) || !validDeviceKind(device.Kind) {
		return Message{}, ErrUnauthorized
	}
	batch, err := canonicalBatchID(device.ID, clientBatch)
	if err != nil {
		return Message{}, err
	}
	return s.createFile(ctx, device.ID, device.Name, device.Kind, fileName, mediaType, batch, expiresIn, limit, uploadBlob(source, limit))
}

// created identifies a path this call owns even if materializing it failed.
type blobMaterializer func(path string) (size int64, created bool, err error)

func uploadBlob(source io.Reader, limit int64) blobMaterializer {
	return func(path string) (int64, bool, error) {
		file, err := os.OpenFile(path, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if err != nil {
			return 0, false, fmt.Errorf("create blob: %w", err)
		}
		written, copyErr := io.Copy(file, io.LimitReader(source, limit+1))
		if copyErr != nil {
			file.Close()
			return 0, true, fmt.Errorf("write blob: %w", copyErr)
		}
		if written > limit {
			file.Close()
			return 0, true, fileTooLarge(limit)
		}
		if err := file.Sync(); err != nil {
			file.Close()
			return 0, true, fmt.Errorf("sync blob: %w", err)
		}
		if err := file.Close(); err != nil {
			return 0, true, fmt.Errorf("close blob: %w", err)
		}
		return written, true, nil
	}
}

func (s *Store) createFile(ctx context.Context, requesterID, senderName string, senderKind DeviceKind, fileName, mediaType, batchID string, expiresIn, limit int64, materialize blobMaterializer) (Message, error) {
	senderName, err := normalizeSenderName(senderName)
	if err != nil {
		return Message{}, err
	}
	fileName, err = normalizeFileName(fileName)
	if err != nil {
		return Message{}, err
	}
	mediaType = normalizeMediaType(mediaType)
	if !validDeviceKind(senderKind) {
		return Message{}, fmt.Errorf("%w: invalid sender kind", ErrInvalid)
	}

	if !validFileLimit(limit) {
		return Message{}, fmt.Errorf("maximum file size %d is outside 1 to %d bytes", limit, MaxFileBytes)
	}
	if expiresIn != 0 && !validCleanupSeconds(expiresIn) {
		return Message{}, ErrInvalid
	}
	id, err := newID()
	if err != nil {
		return Message{}, err
	}
	blobName := id + ".blob"
	finalPath := filepath.Join(s.blobsDir, blobName)
	written, created, err := materialize(finalPath)
	keepFile := false
	defer func() {
		if created && !keepFile {
			os.Remove(finalPath)
		}
	}()
	if err != nil {
		return Message{}, err
	}

	now := time.Now().UTC()
	createdAt := now.Format(time.RFC3339Nano)
	expiresAt := expiresAtFor(now, expiresIn)
	var presentation string
	sequence, err := s.insertMessage(ctx, `
  INSERT INTO messages (timeline_id,id,kind,sender_name,sender_kind,sender_device_id,file_name,media_type,file_size,blob_name,created_at,batch_id,expires_at,file_presentation)
  SELECT t.id,?,'file',?,?,NULLIF(?,''),?,?,?,?,?,NULLIF(?,''),NULLIF(?,''),`+newImagePresentationSQL,
		[]any{id, senderName, senderKind, requesterID, fileName, mediaType, written, blobName, createdAt, batchID, expiresAt, mediaType, written}, requesterID, senderName, senderKind, replyTarget{}, &presentation)
	if err != nil {
		return Message{}, fmt.Errorf("insert file message: %w", err)
	}
	keepFile = true
	return Message{
		ID:             id,
		Sequence:       sequence,
		Kind:           KindFile,
		BatchID:        batchID,
		SenderName:     senderName,
		SenderKind:     senderKind,
		SenderDeviceID: requesterID,
		CreatedAt:      createdAt,
		ExpiresAt:      expiresAt,
		File: &FileInfo{
			Name:         fileName,
			MediaType:    mediaType,
			Size:         written,
			DownloadURL:  "/api/v1/files/" + id,
			Presentation: presentation,
		},
	}, nil
}

// messageColumns is the column order scanMessage reads.
const messageColumns = `sequence, id, kind, sender_name, sender_kind, sender_device_id, text_body, file_name, media_type, file_size, blob_name, created_at, file_presentation`

func (s *Store) ListMessages(ctx context.Context, after int64, limit int) ([]Message, int64, error) {
	return s.listMessagesAfter(ctx, after, limit, false)
}

func (s *Store) listMessagesAfter(ctx context.Context, after int64, limit int, liveOnly bool) ([]Message, int64, error) {
	filter := ""
	if liveOnly {
		filter = ` AND NOT EXISTS(SELECT 1 FROM retractions r WHERE r.message_id=m.id)`
	}
	messages, err := s.queryModernMessages(ctx, selectModernMessage+`WHERE m.timeline_id = ? AND m.sequence > ?`+filter+` ORDER BY m.sequence LIMIT ?`, timelineID(ctx), after, limit)
	if len(messages) > 0 {
		after = messages[len(messages)-1].Sequence
	}
	return messages, after, err
}

// Retractions have their own cursor so removing an old message cannot be
// missed by a client that has already read past its message sequence.
func (s *Store) ListRetractions(ctx context.Context, after int64, limit int) ([]string, int64, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT r.sequence, r.message_id FROM retractions r JOIN timelines t ON t.id = r.timeline_id
		WHERE r.timeline_id = ? AND r.sequence > ? ORDER BY r.sequence LIMIT ?`, timelineID(ctx), after, limit)
	if err != nil {
		return nil, after, err
	}
	defer rows.Close()
	ids := make([]string, 0)
	next := after
	for rows.Next() {
		var id string
		if err := rows.Scan(&next, &id); err != nil {
			return nil, after, err
		}
		ids = append(ids, id)
	}
	return ids, next, rows.Err()
}

func (s *Store) RetractMessage(ctx context.Context, requesterID, id string) error {
	if !validID(id) {
		return ErrNotFound
	}
	tx, err := s.beginContentWrite(ctx)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	scope := timelineID(ctx)
	// Claim intent under the write lock before diagnosing a no-op (including
	// idempotent retries). No caller-supplied ID alone can authorize unlink.
	if _, err := tx.ExecContext(ctx, `INSERT INTO retractions(message_id,timeline_id)
		SELECT m.id,m.timeline_id FROM messages m JOIN timelines t ON t.id = m.timeline_id
		WHERE m.timeline_id = ? AND m.id = ? AND EXISTS (SELECT 1 FROM devices WHERE id = ?)
		ON CONFLICT(message_id) DO NOTHING`, scope, id, requesterID); err != nil {
		return err
	}
	var live, available, intent bool
	if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM devices WHERE id = ?),
		EXISTS(SELECT 1 FROM timelines WHERE id = ?), EXISTS(SELECT 1 FROM retractions WHERE timeline_id = ? AND message_id = ?)`,
		requesterID, scope, scope, id).Scan(&live, &available, &intent); err != nil {
		return err
	}
	if !live {
		return ErrUnauthorized
	}
	if !available {
		return ErrTimelineNotFound
	}
	if !intent {
		return ErrNotFound
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	return s.finishTimelineRetraction(ctx, scope, id)
}

// Publish only after unlink succeeds. Assign the sequence at completion, not
// intent, so a slow/failed deletion cannot fall behind a recipient's cursor.
func (s *Store) finishRetraction(ctx context.Context, id string) error {
	return s.finishTimelineRetraction(ctx, timelineID(ctx), id)
}

func (s *Store) removeRetractedBlob(id string) error {
	for _, suffix := range blobSuffixes {
		if err := os.Remove(filepath.Join(s.blobsDir, id+suffix)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return fmt.Errorf("remove retracted blob: %w", err)
		}
	}
	return nil
}

// Resume durable intents before serving requests after a restart.
func (s *Store) cleanupRetractions(ctx context.Context) error {
	for {
		rows, err := s.db.QueryContext(ctx, `SELECT timeline_id, message_id FROM retractions WHERE sequence IS NULL LIMIT 128`)
		if err != nil {
			return err
		}
		type intent struct{ scope, id string }
		var pending []intent
		for rows.Next() {
			var p intent
			if err := rows.Scan(&p.scope, &p.id); err != nil {
				rows.Close()
				return err
			}
			pending = append(pending, p)
		}
		err = rows.Err()
		rows.Close()
		if err != nil || len(pending) == 0 {
			return err
		}
		for _, p := range pending {
			if err := s.finishTimelineRetraction(ctx, p.scope, p.id); err != nil {
				return err
			}
		}
	}
}

func (s *Store) OpenFile(ctx context.Context, id string) (Message, *os.File, error) {
	if !validID(id) {
		return Message{}, nil, ErrNotFound
	}
	row := s.db.QueryRowContext(ctx, selectModernMessage+`WHERE m.timeline_id = ? AND m.id = ?
		AND NOT EXISTS (SELECT 1 FROM retractions WHERE message_id = m.id)`, timelineID(ctx), id)
	message, blobName, err := scanModernMessage(row)
	if errors.Is(err, sql.ErrNoRows) {
		return Message{}, nil, ErrNotFound
	}
	if err != nil {
		return Message{}, nil, err
	}
	if message.Kind != KindFile {
		return Message{}, nil, ErrNotFound
	}
	file, err := s.openStoredBlob(id, blobName, message.File.Size)
	if err != nil {
		return Message{}, nil, err
	}
	return message, file, nil
}

type rowScanner interface {
	Scan(dest ...any) error
}

func scanMessage(row rowScanner) (Message, string, error) {
	var (
		message        Message
		kind           string
		senderKind     sql.NullString
		senderDeviceID sql.NullString
		text           sql.NullString
		fileName       sql.NullString
		mediaType      sql.NullString
		fileSize       sql.NullInt64
		blobName       sql.NullString
		presentation   sql.NullString
	)
	if err := row.Scan(
		&message.Sequence,
		&message.ID,
		&kind,
		&message.SenderName,
		&senderKind,
		&senderDeviceID,
		&text,
		&fileName,
		&mediaType,
		&fileSize,
		&blobName,
		&message.CreatedAt,
		&presentation,
	); err != nil {
		return Message{}, "", err
	}
	var err error
	message.SenderKind, err = normalizeDeviceKind(senderKind.String, message.SenderName)
	if err != nil || senderKind.Valid && string(message.SenderKind) != senderKind.String {
		return Message{}, "", fmt.Errorf("stored sender kind is invalid")
	}
	if senderDeviceID.Valid {
		if !validID(senderDeviceID.String) {
			return Message{}, "", fmt.Errorf("stored sender device id is invalid")
		}
		message.SenderDeviceID = senderDeviceID.String
	}

	switch Kind(kind) {
	case KindText:
		if !text.Valid || fileName.Valid || mediaType.Valid || fileSize.Valid || blobName.Valid || presentation.Valid {
			return Message{}, "", fmt.Errorf("stored text metadata is inconsistent")
		}
		message.Kind = KindText
		message.Text = &text.String
	case KindFile:
		if text.Valid || !fileName.Valid || !mediaType.Valid || !fileSize.Valid || !blobName.Valid {
			return Message{}, "", fmt.Errorf("stored file metadata is inconsistent")
		}
		message.Kind = KindFile
		message.File = &FileInfo{
			Name:         fileName.String,
			MediaType:    mediaType.String,
			Size:         fileSize.Int64,
			DownloadURL:  "/api/v1/files/" + message.ID,
			Presentation: presentation.String,
		}
	default:
		return Message{}, "", fmt.Errorf("unknown stored message kind %q", kind)
	}
	if err := validateStoredMessage(message, blobName.String); err != nil {
		return Message{}, "", err
	}
	return message, blobName.String, nil
}

func validateStoredMessage(message Message, blobName string) error {
	if !validID(message.ID) {
		return fmt.Errorf("stored message id is invalid")
	}
	createdAt, err := time.Parse(time.RFC3339Nano, message.CreatedAt)
	if err != nil || createdAt.UTC().Format(time.RFC3339Nano) != message.CreatedAt {
		return fmt.Errorf("stored message timestamp is not canonical UTC RFC 3339")
	}
	senderName, err := normalizeSenderName(message.SenderName)
	if err != nil || senderName != message.SenderName {
		return fmt.Errorf("stored sender name is invalid")
	}
	if !validDeviceKind(message.SenderKind) {
		return fmt.Errorf("stored sender kind is invalid")
	}
	switch message.Kind {
	case KindText:
		if message.Text == nil || validateText(*message.Text) != nil || message.File != nil || blobName != "" {
			return fmt.Errorf("stored text message is invalid")
		}
	case KindFile:
		if message.Text != nil || message.File == nil || message.File.Size < 0 || message.File.Size > MaxFileBytes {
			return fmt.Errorf("stored file message is invalid")
		}
		if !validFilePresentation(*message.File) {
			return fmt.Errorf("stored file presentation is invalid")
		}
		fileName, err := normalizeFileName(message.File.Name)
		if err != nil || fileName != message.File.Name || normalizeMediaType(message.File.MediaType) != message.File.MediaType || blobName != message.ID+".blob" {
			return fmt.Errorf("stored file message is invalid")
		}
	default:
		return fmt.Errorf("unknown stored message kind %q", message.Kind)
	}
	return nil
}

func (s *Store) insertMessage(ctx context.Context, insert string, args []any, requesterID, sender string, kind DeviceKind, reply replyTarget, presentation *string) (int64, error) {
	// Scan can fail (e.g. on cancellation) after SQLite has inserted the
	// row. Do not commit until we have its sequence: a failed upload unlinks
	// its blob as soon as this function returns.
	tx, err := s.beginContentWrite(ctx)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	if err := checkForwardMessage(ctx, tx); err != nil {
		return 0, err
	}
	var sequence int64
	var storedPresentation string
	scope := timelineID(ctx)
	err = tx.QueryRowContext(ctx, insert+` FROM timelines t WHERE t.id = ? AND (? = '' OR EXISTS (
		SELECT 1 FROM devices WHERE id = ? AND name = ? AND (kind = ? OR (kind IS NULL AND ? = ?))
	)) AND (? = '' OR `+replyOriginalAdmissible+`)
	RETURNING sequence, COALESCE(file_presentation, '')`, append(args, scope, requesterID, requesterID, sender, kind, kind, inferDeviceKind(sender), reply.ID, reply.ID, scope, reply.Group)...).Scan(&sequence, &storedPresentation)
	if errors.Is(err, sql.ErrNoRows) {
		var available, authorized, original bool
		if err := tx.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM timelines WHERE id = ?),
			? = '' OR EXISTS(SELECT 1 FROM devices WHERE id = ? AND name = ? AND (kind = ? OR (kind IS NULL AND ? = ?))),
			? = '' OR `+replyOriginalAdmissible,
			scope, requesterID, requesterID, sender, kind, kind, inferDeviceKind(sender), reply.ID, reply.ID, scope, reply.Group).Scan(&available, &authorized, &original); err != nil {
			return 0, err
		}
		if !available {
			return 0, ErrTimelineNotFound
		}
		if !authorized {
			return 0, ErrUnauthorized
		}
		if !original {
			return 0, errReplyUnavailable
		}
		return 0, ErrUnauthorized
	}
	if err != nil {
		return 0, err
	}
	if err := recordSend(ctx, tx, requesterID); err != nil {
		return 0, err
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	if presentation != nil {
		*presentation = storedPresentation
	}
	return sequence, nil
}

func (s *Store) openStoredBlob(id, blobName string, size int64) (*os.File, error) {
	if !validID(id) || blobName != id+".blob" {
		return nil, fmt.Errorf("stored file metadata is inconsistent")
	}
	path := filepath.Join(s.blobsDir, blobName)
	original, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("inspect blob: %w", err)
	}
	if !original.Mode().IsRegular() {
		return nil, fmt.Errorf("stored blob is not a regular file")
	}
	file, err := os.Open(path)
	if errors.Is(err, os.ErrNotExist) {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, fmt.Errorf("open blob: %w", err)
	}
	info, err := file.Stat()
	if err != nil {
		file.Close()
		return nil, fmt.Errorf("stat blob: %w", err)
	}
	if !os.SameFile(original, info) {
		file.Close()
		return nil, fmt.Errorf("stored blob was replaced")
	}
	if info.Size() != size {
		file.Close()
		return nil, fmt.Errorf("stored blob size does not match metadata")
	}
	return file, nil
}
