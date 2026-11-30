CREATE TABLE IF NOT EXISTS library_folder (
    id TEXT PRIMARY KEY,
    relative_path TEXT NOT NULL UNIQUE,
    parent_path TEXT,
    name TEXT NOT NULL,
    modified_at INTEGER NOT NULL,
    available INTEGER NOT NULL DEFAULT 1,
    last_seen_scan TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_folder_parent ON library_folder (parent_path, available);

CREATE TABLE IF NOT EXISTS library_owner (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    write_path TEXT
);

CREATE TABLE IF NOT EXISTS media_favorite (
    media_id TEXT PRIMARY KEY REFERENCES media(id),
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS media_progress (
    media_id TEXT PRIMARY KEY REFERENCES media(id),
    position_ms INTEGER NOT NULL,
    duration_ms INTEGER,
    watched INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    source TEXT NOT NULL,
    session_id TEXT
);

CREATE TABLE IF NOT EXISTS playback_history (
    id TEXT PRIMARY KEY,
    media_id TEXT NOT NULL REFERENCES media(id),
    position_ms INTEGER NOT NULL DEFAULT 0,
    duration_ms INTEGER,
    watched INTEGER NOT NULL DEFAULT 0,
    started_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    source TEXT NOT NULL,
    event_seq INTEGER NOT NULL DEFAULT -1
);

CREATE INDEX IF NOT EXISTS idx_history_time ON playback_history (updated_at DESC);

CREATE TABLE IF NOT EXISTS completed_upload (
    id TEXT PRIMARY KEY
);

CREATE TABLE IF NOT EXISTS playback_ticket (
    token_hash TEXT PRIMARY KEY,
    media_id TEXT NOT NULL REFERENCES media(id),
    expires_at INTEGER NOT NULL
);
