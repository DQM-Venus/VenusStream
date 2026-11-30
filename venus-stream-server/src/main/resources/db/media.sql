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
