package events

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"time"

	_ "github.com/mattn/go-sqlite3"
)

type SQLiteJournal struct {
	db *sql.DB
}

func OpenSQLite(path string) (*SQLiteJournal, error) {
	if path == "" {
		return nil, errors.New("database path is required")
	}

	dsn := fmt.Sprintf("file:%s?_busy_timeout=5000&_journal_mode=WAL&_foreign_keys=on", path)
	db, err := sql.Open("sqlite3", dsn)
	if err != nil {
		return nil, fmt.Errorf("open sqlite: %w", err)
	}
	db.SetMaxOpenConns(1)
	db.SetMaxIdleConns(1)

	journal := &SQLiteJournal{db: db}
	if err := journal.migrate(context.Background()); err != nil {
		db.Close()
		return nil, err
	}
	return journal, nil
}

func (j *SQLiteJournal) migrate(ctx context.Context) error {
	const schema = `
CREATE TABLE IF NOT EXISTS events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    kind TEXT NOT NULL,
    agent TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL,
    body TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL,
    artifact_json TEXT NOT NULL DEFAULT ''
);
CREATE TABLE IF NOT EXISTS documents (
    agent TEXT NOT NULL,
    document_id TEXT NOT NULL,
    event_id INTEGER NOT NULL UNIQUE REFERENCES events(id),
    PRIMARY KEY(agent, document_id)
);
CREATE TABLE IF NOT EXISTS voice_replies (
    request_id TEXT PRIMARY KEY,
    event_id INTEGER NOT NULL UNIQUE REFERENCES events(id)
);
CREATE TABLE IF NOT EXISTS device_acks (
    device_id TEXT PRIMARY KEY,
    through_id INTEGER NOT NULL CHECK (through_id >= 0),
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS pairing_codes (
    secret_hash BLOB PRIMARY KEY,
    expires_at TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT PRIMARY KEY,
    name TEXT NOT NULL DEFAULT '',
    token_hash BLOB NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    revoked_at TEXT
);
CREATE TABLE IF NOT EXISTS device_app_versions (
    device_id TEXT PRIMARY KEY REFERENCES devices(device_id) ON DELETE CASCADE,
    package_name TEXT NOT NULL,
    version_code INTEGER NOT NULL CHECK (version_code > 0),
    version_name TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS agent_tokens (
    token_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash BLOB NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    last_used_at TEXT,
    revoked_at TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS agent_tokens_active_name
ON agent_tokens(name) WHERE revoked_at IS NULL;
CREATE TABLE IF NOT EXISTS publisher_tokens (
    token_id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    token_hash BLOB NOT NULL UNIQUE,
    created_at TEXT NOT NULL,
    last_used_at TEXT,
    revoked_at TEXT
);
CREATE UNIQUE INDEX IF NOT EXISTS publisher_tokens_active_name
ON publisher_tokens(name) WHERE revoked_at IS NULL;
CREATE TABLE IF NOT EXISTS releases (
    artifact_id TEXT PRIMARY KEY,
    publisher_token_id TEXT NOT NULL REFERENCES publisher_tokens(token_id),
    publisher_name TEXT NOT NULL,
    package_name TEXT NOT NULL,
    version_code INTEGER NOT NULL CHECK(version_code > 0),
    version_name TEXT NOT NULL,
    size INTEGER NOT NULL CHECK(size > 0),
    sha256 TEXT NOT NULL,
    storage_name TEXT NOT NULL UNIQUE,
    release_notes TEXT NOT NULL DEFAULT '',
    source_revision TEXT NOT NULL DEFAULT '',
    build_id TEXT NOT NULL DEFAULT '',
    idempotency_key TEXT NOT NULL,
    event_id INTEGER NOT NULL UNIQUE REFERENCES events(id),
    created_at TEXT NOT NULL,
    UNIQUE(publisher_token_id, idempotency_key)
);
CREATE TABLE IF NOT EXISTS pager_state (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    message TEXT NOT NULL,
    event_id INTEGER NOT NULL CHECK (event_id > 0),
    updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS agent_messages (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    event_id INTEGER NOT NULL UNIQUE REFERENCES events(id),
    agent TEXT NOT NULL,
    thread_id TEXT NOT NULL,
    turn_id TEXT NOT NULL,
    cwd TEXT NOT NULL DEFAULT '',
    title TEXT NOT NULL,
    body TEXT NOT NULL,
    created_at TEXT NOT NULL,
    UNIQUE(agent, turn_id)
);`
	if _, err := j.db.ExecContext(ctx, schema); err != nil {
		return fmt.Errorf("migrate sqlite: %w", err)
	}
	if err := j.ensureColumn(ctx, "events", "artifact_json",
		`ALTER TABLE events ADD COLUMN artifact_json TEXT NOT NULL DEFAULT ''`); err != nil {
		return err
	}
	if err := j.migrateOpenReleasePolicy(ctx); err != nil {
		return err
	}
	return nil
}

func (j *SQLiteJournal) migrateOpenReleasePolicy(ctx context.Context) error {
	legacy, err := j.hasColumn(ctx, "releases", "signer_sha256")
	if err != nil {
		return err
	}
	if legacy {
		tx, err := j.db.BeginTx(ctx, nil)
		if err != nil {
			return fmt.Errorf("begin release policy migration: %w", err)
		}
		defer tx.Rollback()
		if _, err := tx.ExecContext(ctx, `
CREATE TABLE releases_open (
    artifact_id TEXT PRIMARY KEY,
    publisher_token_id TEXT NOT NULL REFERENCES publisher_tokens(token_id),
    publisher_name TEXT NOT NULL,
    package_name TEXT NOT NULL,
    version_code INTEGER NOT NULL CHECK(version_code > 0),
    version_name TEXT NOT NULL,
    size INTEGER NOT NULL CHECK(size > 0),
    sha256 TEXT NOT NULL,
    storage_name TEXT NOT NULL UNIQUE,
    release_notes TEXT NOT NULL DEFAULT '',
    source_revision TEXT NOT NULL DEFAULT '',
    build_id TEXT NOT NULL DEFAULT '',
    idempotency_key TEXT NOT NULL,
    event_id INTEGER NOT NULL UNIQUE REFERENCES events(id),
    created_at TEXT NOT NULL,
    UNIQUE(publisher_token_id, idempotency_key)
);
INSERT INTO releases_open(
    artifact_id, publisher_token_id, publisher_name, package_name,
    version_code, version_name, size, sha256, storage_name,
    release_notes, source_revision, build_id, idempotency_key, event_id, created_at
)
SELECT artifact_id, publisher_token_id, publisher_name, package_name,
       version_code, version_name, size, sha256, storage_name,
       release_notes, source_revision, build_id, idempotency_key, event_id, created_at
FROM releases;
DROP TABLE releases;
ALTER TABLE releases_open RENAME TO releases;`); err != nil {
			return fmt.Errorf("migrate release records: %w", err)
		}
		if err := tx.Commit(); err != nil {
			return fmt.Errorf("commit release policy migration: %w", err)
		}
	}
	if _, err := j.db.ExecContext(ctx, `
DROP TABLE IF EXISTS publisher_packages;
DROP TABLE IF EXISTS device_packages;`); err != nil {
		return fmt.Errorf("drop obsolete package policies: %w", err)
	}
	if _, err := j.db.ExecContext(ctx, `PRAGMA user_version = 2`); err != nil {
		return fmt.Errorf("record release schema version: %w", err)
	}
	return nil
}

func (j *SQLiteJournal) hasColumn(ctx context.Context, table, column string) (bool, error) {
	rows, err := j.db.QueryContext(ctx, `PRAGMA table_info(`+table+`)`)
	if err != nil {
		return false, fmt.Errorf("inspect %s schema: %w", table, err)
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, valueType string
		var notNull, primaryKey int
		var defaultValue any
		if err := rows.Scan(&cid, &name, &valueType, &notNull, &defaultValue, &primaryKey); err != nil {
			return false, fmt.Errorf("scan %s schema: %w", table, err)
		}
		if name == column {
			return true, nil
		}
	}
	return false, rows.Err()
}

func (j *SQLiteJournal) ensureColumn(ctx context.Context, table, column, statement string) error {
	rows, err := j.db.QueryContext(ctx, `PRAGMA table_info(`+table+`)`)
	if err != nil {
		return fmt.Errorf("inspect %s schema: %w", table, err)
	}
	defer rows.Close()
	for rows.Next() {
		var cid int
		var name, valueType string
		var notNull, primaryKey int
		var defaultValue sql.NullString
		if err := rows.Scan(&cid, &name, &valueType, &notNull, &defaultValue, &primaryKey); err != nil {
			return fmt.Errorf("scan %s schema: %w", table, err)
		}
		if name == column {
			return nil
		}
	}
	if err := rows.Err(); err != nil {
		return fmt.Errorf("iterate %s schema: %w", table, err)
	}
	if _, err := j.db.ExecContext(ctx, statement); err != nil {
		return fmt.Errorf("add %s.%s: %w", table, column, err)
	}
	return nil
}

func (j *SQLiteJournal) CreateAgentToken(
	ctx context.Context,
	tokenID string,
	name string,
	tokenHash []byte,
) error {
	if tokenID == "" || name == "" || len(tokenHash) != 32 {
		return errors.New("agent token id, name, and 32-byte hash are required")
	}
	var exists int
	if err := j.db.QueryRowContext(ctx, `
SELECT EXISTS(
    SELECT 1 FROM agent_tokens
    WHERE token_id = ? OR token_hash = ? OR (name = ? AND revoked_at IS NULL)
)`, tokenID, tokenHash, name).Scan(&exists); err != nil {
		return fmt.Errorf("check agent token: %w", err)
	}
	if exists != 0 {
		return ErrAgentExists
	}
	_, err := j.db.ExecContext(ctx, `
INSERT INTO agent_tokens(token_id, name, token_hash, created_at)
VALUES(?, ?, ?, ?)`, tokenID, name, tokenHash, time.Now().UTC().Format(time.RFC3339Nano))
	if err != nil {
		if checkErr := j.db.QueryRowContext(ctx, `
SELECT EXISTS(
    SELECT 1 FROM agent_tokens
    WHERE token_id = ? OR token_hash = ? OR (name = ? AND revoked_at IS NULL)
)`, tokenID, tokenHash, name).Scan(&exists); checkErr == nil && exists != 0 {
			return ErrAgentExists
		}
		return fmt.Errorf("create agent token: %w", err)
	}
	return nil
}

func (j *SQLiteJournal) AuthenticateAgent(
	ctx context.Context,
	tokenID string,
	tokenHash []byte,
) (AgentTokenInfo, error) {
	if tokenID == "" || len(tokenHash) != 32 {
		return AgentTokenInfo{}, ErrAgentUnauthorized
	}
	var info AgentTokenInfo
	var createdAt string
	err := j.db.QueryRowContext(ctx, `
SELECT token_id, name, created_at
FROM agent_tokens
WHERE token_id = ? AND token_hash = ? AND revoked_at IS NULL`, tokenID, tokenHash).Scan(
		&info.ID, &info.Name, &createdAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return AgentTokenInfo{}, ErrAgentUnauthorized
	}
	if err != nil {
		return AgentTokenInfo{}, fmt.Errorf("authenticate agent: %w", err)
	}
	info.CreatedAt, err = time.Parse(time.RFC3339Nano, createdAt)
	if err != nil {
		return AgentTokenInfo{}, fmt.Errorf("parse agent token creation time: %w", err)
	}
	now := time.Now().UTC()
	if _, err := j.db.ExecContext(ctx,
		`UPDATE agent_tokens SET last_used_at = ? WHERE token_id = ?`,
		now.Format(time.RFC3339Nano), info.ID,
	); err != nil {
		return AgentTokenInfo{}, fmt.Errorf("update agent token activity: %w", err)
	}
	info.LastUsedAt = &now
	return info, nil
}

func (j *SQLiteJournal) RevokeAgentToken(ctx context.Context, tokenID string) error {
	if tokenID == "" {
		return errors.New("agent token id is required")
	}
	result, err := j.db.ExecContext(ctx, `
UPDATE agent_tokens SET revoked_at = ?
WHERE token_id = ? AND revoked_at IS NULL`,
		time.Now().UTC().Format(time.RFC3339Nano), tokenID,
	)
	if err != nil {
		return fmt.Errorf("revoke agent token: %w", err)
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("read agent token revoke result: %w", err)
	}
	if updated != 1 {
		return ErrAgentUnauthorized
	}
	return nil
}

func (j *SQLiteJournal) ListAgentTokens(ctx context.Context) ([]AgentTokenInfo, error) {
	rows, err := j.db.QueryContext(ctx, `
SELECT token_id, name, created_at, last_used_at, revoked_at
FROM agent_tokens
ORDER BY created_at, token_id`)
	if err != nil {
		return nil, fmt.Errorf("list agent tokens: %w", err)
	}
	defer rows.Close()
	var tokens []AgentTokenInfo
	for rows.Next() {
		var info AgentTokenInfo
		var createdAt string
		var lastUsedAt, revokedAt sql.NullString
		if err := rows.Scan(&info.ID, &info.Name, &createdAt, &lastUsedAt, &revokedAt); err != nil {
			return nil, fmt.Errorf("scan agent token: %w", err)
		}
		info.CreatedAt, err = time.Parse(time.RFC3339Nano, createdAt)
		if err != nil {
			return nil, fmt.Errorf("parse agent token creation time: %w", err)
		}
		if lastUsedAt.Valid {
			value, err := time.Parse(time.RFC3339Nano, lastUsedAt.String)
			if err != nil {
				return nil, fmt.Errorf("parse agent token activity time: %w", err)
			}
			info.LastUsedAt = &value
		}
		if revokedAt.Valid {
			value, err := time.Parse(time.RFC3339Nano, revokedAt.String)
			if err != nil {
				return nil, fmt.Errorf("parse agent token revocation time: %w", err)
			}
			info.RevokedAt = &value
		}
		tokens = append(tokens, info)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate agent tokens: %w", err)
	}
	return tokens, nil
}

func (j *SQLiteJournal) CreatePairingCode(ctx context.Context, secretHash []byte, expiresAt time.Time) error {
	if len(secretHash) != 32 {
		return errors.New("pairing secret hash must be 32 bytes")
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	_, err := j.db.ExecContext(ctx, `
DELETE FROM pairing_codes WHERE expires_at <= ?;
INSERT INTO pairing_codes(secret_hash, expires_at, created_at) VALUES(?, ?, ?);`,
		now, secretHash, expiresAt.UTC().Format(time.RFC3339Nano), now)
	if err != nil {
		return fmt.Errorf("create pairing code: %w", err)
	}
	return nil
}

func (j *SQLiteJournal) RedeemPairingCode(
	ctx context.Context,
	secretHash []byte,
	deviceID string,
	name string,
	tokenHash []byte,
) error {
	if len(secretHash) != 32 || len(tokenHash) != 32 || deviceID == "" {
		return ErrInvalidPairingCode
	}
	tx, err := j.db.BeginTx(ctx, nil)
	if err != nil {
		return fmt.Errorf("begin pairing transaction: %w", err)
	}
	defer tx.Rollback()

	now := time.Now().UTC().Format(time.RFC3339Nano)
	result, err := tx.ExecContext(ctx,
		`DELETE FROM pairing_codes WHERE secret_hash = ? AND expires_at > ?`, secretHash, now)
	if err != nil {
		return fmt.Errorf("consume pairing code: %w", err)
	}
	consumed, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("read pairing result: %w", err)
	}
	if consumed != 1 {
		return ErrInvalidPairingCode
	}

	_, err = tx.ExecContext(ctx, `
INSERT INTO devices(device_id, name, token_hash, created_at, last_seen_at, revoked_at)
VALUES(?, ?, ?, ?, ?, NULL)
ON CONFLICT(device_id) DO UPDATE SET
    name = excluded.name,
    token_hash = excluded.token_hash,
    last_seen_at = excluded.last_seen_at,
    revoked_at = NULL`, deviceID, name, tokenHash, now, now)
	if err != nil {
		return fmt.Errorf("store device credential: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `DELETE FROM device_app_versions WHERE device_id = ?`, deviceID); err != nil {
		return fmt.Errorf("reset device app version on pairing: %w", err)
	}
	_, err = tx.ExecContext(ctx, `
INSERT INTO device_acks(device_id, through_id, updated_at)
VALUES(?, COALESCE((SELECT max(id) FROM events), 0), ?)
ON CONFLICT(device_id) DO NOTHING`, deviceID, now)
	if err != nil {
		return fmt.Errorf("initialize device acknowledgement cursor: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return fmt.Errorf("commit pairing transaction: %w", err)
	}
	return nil
}

func (j *SQLiteJournal) AuthenticateDevice(ctx context.Context, tokenHash []byte) (string, error) {
	if len(tokenHash) != 32 {
		return "", ErrUnauthorized
	}
	var deviceID string
	err := j.db.QueryRowContext(ctx,
		`SELECT device_id FROM devices WHERE token_hash = ? AND revoked_at IS NULL`, tokenHash,
	).Scan(&deviceID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", ErrUnauthorized
	}
	if err != nil {
		return "", fmt.Errorf("authenticate device: %w", err)
	}
	if _, err := j.db.ExecContext(ctx,
		`UPDATE devices SET last_seen_at = ? WHERE device_id = ?`,
		time.Now().UTC().Format(time.RFC3339Nano), deviceID,
	); err != nil {
		return "", fmt.Errorf("update device activity: %w", err)
	}
	return deviceID, nil
}

func (j *SQLiteJournal) RevokeDevice(ctx context.Context, deviceID string) error {
	if deviceID == "" {
		return errors.New("device id is required")
	}
	result, err := j.db.ExecContext(ctx,
		`UPDATE devices SET revoked_at = ? WHERE device_id = ? AND revoked_at IS NULL`,
		time.Now().UTC().Format(time.RFC3339Nano), deviceID,
	)
	if err != nil {
		return fmt.Errorf("revoke device: %w", err)
	}
	updated, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("read revoke result: %w", err)
	}
	if updated != 1 {
		return ErrUnauthorized
	}
	return nil
}

func (j *SQLiteJournal) ListDevices(ctx context.Context) ([]DeviceInfo, error) {
	rows, err := j.db.QueryContext(ctx, `
SELECT d.device_id, d.name, d.created_at, d.last_seen_at, d.revoked_at,
       coalesce(a.through_id, 0), coalesce(v.package_name, ''),
       coalesce(v.version_code, 0), coalesce(v.version_name, '')
FROM devices d
LEFT JOIN device_acks a ON a.device_id = d.device_id
LEFT JOIN device_app_versions v ON v.device_id = d.device_id
ORDER BY d.created_at, d.device_id`)
	if err != nil {
		return nil, fmt.Errorf("list devices: %w", err)
	}
	defer rows.Close()
	var devices []DeviceInfo
	for rows.Next() {
		var device DeviceInfo
		var createdAt, lastSeenAt string
		var revokedAt sql.NullString
		if err := rows.Scan(&device.ID, &device.Name, &createdAt, &lastSeenAt, &revokedAt, &device.AckThrough,
			&device.AppVersion.Package, &device.AppVersion.Code, &device.AppVersion.Name); err != nil {
			return nil, fmt.Errorf("scan device: %w", err)
		}
		device.CreatedAt, err = time.Parse(time.RFC3339Nano, createdAt)
		if err != nil {
			return nil, fmt.Errorf("parse device creation time: %w", err)
		}
		device.LastSeenAt, err = time.Parse(time.RFC3339Nano, lastSeenAt)
		if err != nil {
			return nil, fmt.Errorf("parse device activity time: %w", err)
		}
		if revokedAt.Valid {
			value, err := time.Parse(time.RFC3339Nano, revokedAt.String)
			if err != nil {
				return nil, fmt.Errorf("parse device revocation time: %w", err)
			}
			device.RevokedAt = &value
		}
		devices = append(devices, device)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate devices: %w", err)
	}
	return devices, nil
}

func (j *SQLiteJournal) RecordDeviceAppVersion(ctx context.Context, deviceID string, tokenHash []byte, version DeviceAppVersion) error {
	if version.Code == 0 {
		_, err := j.db.ExecContext(ctx, `
DELETE FROM device_app_versions WHERE device_id IN (
    SELECT device_id FROM devices WHERE device_id = ? AND token_hash = ? AND revoked_at IS NULL
)`, deviceID, tokenHash)
		return err
	}
	_, err := j.db.ExecContext(ctx, `
INSERT INTO device_app_versions (device_id, package_name, version_code, version_name)
SELECT device_id, ?, ?, ? FROM devices WHERE device_id = ? AND token_hash = ? AND revoked_at IS NULL
ON CONFLICT(device_id) DO UPDATE SET package_name = excluded.package_name,
    version_code = excluded.version_code, version_name = excluded.version_name
`, version.Package, version.Code, version.Name, deviceID, tokenHash)
	return err
}

func (j *SQLiteJournal) Stats(ctx context.Context) (ServerStats, error) {
	var stats ServerStats
	err := j.db.QueryRowContext(ctx, `
SELECT
    (SELECT count(*) FROM events),
    (SELECT coalesce(max(id), 0) FROM events),
    (SELECT count(*) FROM devices),
    (SELECT count(*) FROM devices WHERE revoked_at IS NULL),
    (SELECT count(*) FROM pairing_codes WHERE expires_at > ?)
`, time.Now().UTC().Format(time.RFC3339Nano)).Scan(
		&stats.EventCount,
		&stats.LatestEventID,
		&stats.DeviceCount,
		&stats.ActiveDeviceCount,
		&stats.ActivePairingCodes,
	)
	if err != nil {
		return ServerStats{}, fmt.Errorf("read server stats: %w", err)
	}
	return stats, nil
}

func (j *SQLiteJournal) SetPagerMessage(ctx context.Context, message string) (Event, error) {
	tx, err := j.db.BeginTx(ctx, nil)
	if err != nil {
		return Event{}, fmt.Errorf("begin pager transaction: %w", err)
	}
	defer tx.Rollback()

	createdAt := time.Now().UTC()
	event := Event{
		Kind:      "pager.message",
		Agent:     "migi-admin",
		Title:     "Migi pager",
		Body:      message,
		CreatedAt: createdAt,
	}
	result, err := tx.ExecContext(ctx,
		`INSERT INTO events(kind, agent, title, body, created_at, artifact_json) VALUES(?, ?, ?, ?, ?, '')`,
		event.Kind,
		event.Agent,
		event.Title,
		event.Body,
		createdAt.Format(time.RFC3339Nano),
	)
	if err != nil {
		return Event{}, fmt.Errorf("append pager event: %w", err)
	}
	id, err := result.LastInsertId()
	if err != nil {
		return Event{}, fmt.Errorf("read pager event id: %w", err)
	}
	event.ID = uint64(id)
	if _, err := tx.ExecContext(ctx, `
INSERT INTO pager_state(singleton, message, event_id, updated_at)
VALUES(1, ?, ?, ?)
ON CONFLICT(singleton) DO UPDATE SET
    message = excluded.message,
    event_id = excluded.event_id,
    updated_at = excluded.updated_at`,
		message, event.ID, createdAt.Format(time.RFC3339Nano),
	); err != nil {
		return Event{}, fmt.Errorf("store pager state: %w", err)
	}
	if err := tx.Commit(); err != nil {
		return Event{}, fmt.Errorf("commit pager transaction: %w", err)
	}
	return event, nil
}

func (j *SQLiteJournal) PagerState(ctx context.Context) (PagerState, error) {
	var state PagerState
	var updatedAt string
	err := j.db.QueryRowContext(ctx,
		`SELECT message, event_id, updated_at FROM pager_state WHERE singleton = 1`,
	).Scan(&state.Message, &state.EventID, &updatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return PagerState{}, nil
	}
	if err != nil {
		return PagerState{}, fmt.Errorf("read pager state: %w", err)
	}
	state.UpdatedAt, err = time.Parse(time.RFC3339Nano, updatedAt)
	if err != nil {
		return PagerState{}, fmt.Errorf("parse pager update time: %w", err)
	}
	return state, nil
}

func (j *SQLiteJournal) Append(ctx context.Context, input Input) (Event, error) {
	createdAt := time.Now().UTC()
	result, err := j.db.ExecContext(
		ctx,
		`INSERT INTO events(kind, agent, title, body, created_at, artifact_json) VALUES(?, ?, ?, ?, ?, '')`,
		input.Kind,
		input.Agent,
		input.Title,
		input.Body,
		createdAt.Format(time.RFC3339Nano),
	)
	if err != nil {
		return Event{}, fmt.Errorf("append event: %w", err)
	}
	id, err := result.LastInsertId()
	if err != nil {
		return Event{}, fmt.Errorf("read event id: %w", err)
	}
	return Event{
		ID:        uint64(id),
		Kind:      input.Kind,
		Agent:     input.Agent,
		Title:     input.Title,
		Body:      input.Body,
		CreatedAt: createdAt,
	}, nil
}

func (j *SQLiteJournal) After(ctx context.Context, after uint64, limit int) ([]Event, error) {
	if after > math.MaxInt64 {
		return nil, errors.New("event cursor exceeds sqlite integer range")
	}
	if limit <= 0 {
		return nil, errors.New("event replay limit must be positive")
	}
	rows, err := j.db.QueryContext(
		ctx,
		`SELECT id, kind, agent, title, body, created_at, artifact_json FROM events WHERE id > ? ORDER BY id LIMIT ?`,
		after, limit,
	)
	if err != nil {
		return nil, fmt.Errorf("query events: %w", err)
	}
	defer rows.Close()

	result := make([]Event, 0)
	for rows.Next() {
		var event Event
		var createdAt, artifactJSON string
		if err := rows.Scan(&event.ID, &event.Kind, &event.Agent, &event.Title, &event.Body, &createdAt, &artifactJSON); err != nil {
			return nil, fmt.Errorf("scan event: %w", err)
		}
		event.CreatedAt, err = time.Parse(time.RFC3339Nano, createdAt)
		if err != nil {
			return nil, fmt.Errorf("parse event timestamp: %w", err)
		}
		if artifactJSON != "" {
			var artifact ArtifactReference
			if err := json.Unmarshal([]byte(artifactJSON), &artifact); err != nil {
				return nil, fmt.Errorf("parse event artifact: %w", err)
			}
			event.Artifact = &artifact
		}
		result = append(result, event)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("iterate events: %w", err)
	}
	return result, nil
}

func (j *SQLiteJournal) Acknowledge(ctx context.Context, deviceID string, through uint64) error {
	if deviceID == "" {
		return errors.New("device id is required")
	}
	if through > math.MaxInt64 {
		return errors.New("ack cursor exceeds sqlite integer range")
	}
	result, err := j.db.ExecContext(ctx, `
INSERT INTO device_acks(device_id, through_id, updated_at)
SELECT ?, ?, ?
WHERE ? <= COALESCE((SELECT max(id) FROM events), 0)
ON CONFLICT(device_id) DO UPDATE SET
    through_id = max(device_acks.through_id, excluded.through_id),
    updated_at = CASE
        WHEN excluded.through_id >= device_acks.through_id THEN excluded.updated_at
        ELSE device_acks.updated_at
    END`, deviceID, through, time.Now().UTC().Format(time.RFC3339Nano), through)
	if err != nil {
		return fmt.Errorf("acknowledge cursor: %w", err)
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return fmt.Errorf("read acknowledgement result: %w", err)
	}
	if changed == 0 {
		return ErrInvalidAcknowledgement
	}
	return nil
}

// StreamCursors reads the device ACK and the end of the journal in one snapshot.
// Events published while the client catches up are live, even on a later page.
func (j *SQLiteJournal) StreamCursors(ctx context.Context, deviceID string) (after, replayThrough uint64, err error) {
	err = j.db.QueryRowContext(ctx, `SELECT
    COALESCE((SELECT through_id FROM device_acks WHERE device_id = ?), 0),
    COALESCE((SELECT MAX(id) FROM events), 0)`, deviceID).Scan(&after, &replayThrough)
	if err != nil {
		return 0, 0, fmt.Errorf("read stream cursors: %w", err)
	}
	return after, replayThrough, nil
}

func (j *SQLiteJournal) Ping(ctx context.Context) error {
	return j.db.PingContext(ctx)
}

func (j *SQLiteJournal) Close() error {
	return j.db.Close()
}
