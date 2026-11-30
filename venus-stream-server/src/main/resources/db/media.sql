CREATE TABLE IF NOT EXISTS media (
    id TEXT PRIMARY KEY,
    relative_path TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL,
    format TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    modified_at INTEGER NOT NULL,
    probe_status TEXT NOT NULL,
    metadata_json TEXT,
    available INTEGER NOT NULL,
    last_seen_scan TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_media_available_title
    ON media (available, title COLLATE NOCASE, id);

CREATE TABLE IF NOT EXISTS favorite_archive_type (
    media_id TEXT PRIMARY KEY REFERENCES media(id) ON DELETE CASCADE,
    revision TEXT NOT NULL,
    comic INTEGER NOT NULL
);
