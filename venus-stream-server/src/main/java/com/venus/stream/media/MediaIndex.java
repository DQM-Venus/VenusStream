package com.venus.stream.media;

import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.io.IOException;
import java.io.File;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.sqlite.SQLiteDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.stereotype.Repository;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Repository
class MediaIndex {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    MediaIndex(SQLiteDataSource source, ObjectMapper json) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(new JdbcTransactionManager(source));
        this.json = json;
    }

    MediaPage search(String query, int page, int size) {
        return transactions.execute(status -> {
            String filter = " FROM media WHERE available = 1 AND instr(lower(title), lower(?)) > 0 AND "
                    + LibraryFiles.audiovisualSql("format");
            long total = jdbc.queryForObject("SELECT COUNT(*)" + filter, Long.class, query);
            List<MediaItem> items = jdbc.query("SELECT *" + filter
                    + " ORDER BY title COLLATE NOCASE, id LIMIT ? OFFSET ?", this::readItem,
                    query, size, (long) page * size);
            return new MediaPage(items, total, page, size);
        });
    }

    Optional<MediaItem> find(String id) {
        return jdbc.query("SELECT * FROM media WHERE id = ? AND available = 1", this::readItem, id)
                .stream().findFirst();
    }

    Optional<String> findPath(String id) {
        return jdbc.queryForList("SELECT relative_path FROM media WHERE id = ? AND available = 1", String.class, id)
                .stream().findFirst();
    }

    List<AudioReference> audioIn(String parent) {
        return inFolder(parent, true);
    }

    List<AudioReference> inFolder(String parent, boolean audio) {
        var names = MediaNames.order();
        if (!audio) return jdbc.query("SELECT id, title FROM media WHERE parent_path=? AND available=1 AND "
                + LibraryFiles.videoSql("format"), (row, n) -> new AudioReference(row.getString("id"), row.getString("title")),
                parent).stream().sorted(Comparator.comparing(AudioReference::title, names).thenComparing(AudioReference::id)).toList();
        var formats = LibraryFiles.audioExtensions();
        var parameters = new ArrayList<String>(formats.size() + 1);
        parameters.add(parent);
        parameters.addAll(formats);
        String placeholders = String.join(",", Collections.nCopies(formats.size(), "?"));
        return jdbc.query("""
                SELECT id, title FROM media
                WHERE parent_path = ? AND available = 1 AND format IN (%s)
                """.formatted(placeholders), (row, number) -> new AudioReference(row.getString("id"), row.getString("title")),
                parameters.toArray()).stream()
                .sorted(Comparator.comparing(AudioReference::title, names).thenComparing(AudioReference::id))
                .toList();
    }

    boolean hasCurrentMetadata(String relative, long size, long modifiedAt) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM media
                WHERE relative_path = ? AND size_bytes = ? AND modified_at = ? AND probe_status = 'ready'
                    AND (? OR json_extract(metadata_json, '$.probeRevision') = ?))
                """, Boolean.class, relative, size, modifiedAt, LibraryFiles.readable(LibraryFiles.extension(Path.of(relative))),
                MediaMetadata.PROBE_REVISION));
    }

    void markSeen(String relative, String scanId) {
        jdbc.update("UPDATE media SET last_seen_scan = ?, available = 1 WHERE relative_path = ?", scanId, relative);
    }

    void identify(Path root, String relative, String identity) {
        if (identity == null) {
            jdbc.update("UPDATE media SET file_identity=NULL WHERE relative_path=? AND file_identity IS NOT NULL", relative);
            return;
        }
        transactions.executeWithoutResult(status -> {
            var atPath = jdbc.queryForList("SELECT id FROM media WHERE relative_path=?", String.class, relative);
            if (atPath.isEmpty()) {
                var matches = jdbc.queryForList("SELECT relative_path FROM media WHERE file_identity=?", String.class, identity);
                if (matches.size() == 1 && movedFrom(root, matches.getFirst(), relative)) {
                    Path path = Path.of(relative);
                    String name = path.getFileName().toString();
                    jdbc.update("""
                            UPDATE media SET relative_path=?,parent_path=?,title=?,format=? WHERE relative_path=?
                            """, relative, FolderIndex.parentOf(relative),
                            name.lastIndexOf('.') > 0 ? name.substring(0, name.lastIndexOf('.')) : name,
                            LibraryFiles.extension(path), matches.getFirst());
                }
            }
            jdbc.update("UPDATE media SET file_identity=? WHERE relative_path=? AND file_identity IS NOT ?",
                    identity, relative, identity);
        });
    }

    private static boolean movedFrom(Path root, String previous, String destination) {
        try {
            Path old = root.resolve(previous).toRealPath();
            return root.relativize(old).toString().equals(destination) && !previous.equals(destination);
        } catch (NoSuchFileException exception) {
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    void save(String relative, long size, long modifiedAt, MediaMetadata metadata, String scanId) {
        save(relative, size, modifiedAt, metadata, scanId, null);
    }

    void save(String relative, long size, long modifiedAt, MediaMetadata metadata, String scanId, String identity) {
        Path path = Path.of(relative);
        String name = path.getFileName().toString();
        int extension = name.lastIndexOf('.');
        String title = extension > 0 ? name.substring(0, extension) : name;
        String format = LibraryFiles.extension(path);
        String details = metadata == null ? null : json.writeValueAsString(metadata);
        jdbc.update("""
                INSERT INTO media (id, relative_path, title, format, size_bytes, modified_at,
                    probe_status, metadata_json, available, last_seen_scan, parent_path, file_identity)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)
                ON CONFLICT (relative_path) DO UPDATE SET title = excluded.title, format = excluded.format,
                    size_bytes = excluded.size_bytes, modified_at = excluded.modified_at,
                    probe_status = excluded.probe_status, metadata_json = excluded.metadata_json,
                    available = 1, last_seen_scan = excluded.last_seen_scan, parent_path = excluded.parent_path,
                    file_identity = excluded.file_identity
                """, UUID.randomUUID().toString(), relative, title, format, size, modifiedAt,
                metadata == null && !LibraryFiles.readable(format) ? "failed" : "ready",
                details, scanId, FolderIndex.parentOf(relative), identity);
    }

    int markMissing(String scanId) {
        return jdbc.update("UPDATE media SET available = 0 WHERE last_seen_scan <> ? AND available = 1", scanId);
    }

    void markMissingUnder(String path, String scanId) {
        String prefix = path + File.separator;
        jdbc.update("""
                UPDATE media SET available=0 WHERE available=1 AND last_seen_scan<>?
                AND (relative_path=? OR substr(relative_path,1,length(?))=?)
                """, scanId, path, prefix, prefix);
    }

    List<RelinkEntry> relinkOptions(boolean available, String query) {
        return jdbc.query("""
                SELECT id,title,relative_path,format FROM media WHERE available=? AND instr(lower(relative_path),lower(?))>0
                ORDER BY title COLLATE NOCASE, id LIMIT 100
                """, (row, number) -> new RelinkEntry(row.getString(1), row.getString(2), row.getString(3),
                LibraryFiles.kind(row.getString(4))), available ? 1 : 0, query);
    }

    void relink(LibraryFiles files, String oldId, String newId) throws IOException {
        if (oldId == null || newId == null || oldId.equals(newId)) throw relinkConflict();
        Path root = files.root();
        transactions.executeWithoutResult(status -> {
            var oldRows = jdbc.queryForList("SELECT relative_path,format FROM media WHERE id=? AND available=0", oldId);
            var newRows = jdbc.queryForList("SELECT relative_path,format FROM media WHERE id=? AND available=1", newId);
            if (oldRows.isEmpty() || newRows.isEmpty()) throw relinkConflict();
            var old = oldRows.getFirst();
            var replacement = newRows.getFirst();
            String oldPath = (String) old.get("relative_path");
            String newPath = (String) replacement.get("relative_path");
            if (!LibraryFiles.kind((String) old.get("format")).equals(LibraryFiles.kind((String) replacement.get("format")))
                    || !Files.notExists(root.resolve(oldPath))) throw relinkConflict();
            try {
                if (files.find(newPath).isEmpty()) throw relinkConflict();
            } catch (IOException exception) {
                throw relinkConflict();
            }
            jdbc.update("""
                    INSERT OR IGNORE INTO media_favorite(media_id,created_at)
                    SELECT ?,created_at FROM media_favorite WHERE media_id=?
                    """, oldId, newId);
            jdbc.update("""
                    INSERT INTO media_progress(media_id,position_ms,duration_ms,watched,updated_at,source,session_id)
                    SELECT ?,position_ms,duration_ms,watched,updated_at,source,NULL FROM media_progress WHERE media_id=?
                    ON CONFLICT(media_id) DO UPDATE SET position_ms=excluded.position_ms,duration_ms=excluded.duration_ms,
                    watched=excluded.watched,updated_at=excluded.updated_at,source=excluded.source,session_id=NULL
                    WHERE excluded.updated_at>media_progress.updated_at
                    """, oldId, newId);
            jdbc.update("UPDATE media_progress SET session_id=NULL WHERE media_id=?", oldId);
            jdbc.update("UPDATE playback_history SET media_id=? WHERE media_id=?", oldId, newId);
            jdbc.update("DELETE FROM media_favorite WHERE media_id=?", newId);
            jdbc.update("DELETE FROM media_progress WHERE media_id=?", newId);
            jdbc.update("""
                    INSERT INTO reader_progress(media_id,revision,page_id,text_offset,encoding,updated_at)
                    SELECT ?,revision,page_id,text_offset,encoding,updated_at FROM reader_progress WHERE media_id=?
                    ON CONFLICT(media_id) DO UPDATE SET revision=excluded.revision,page_id=excluded.page_id,
                    text_offset=excluded.text_offset,encoding=excluded.encoding,updated_at=excluded.updated_at
                    WHERE excluded.updated_at > reader_progress.updated_at
                    """, oldId, newId);
            jdbc.update("DELETE FROM reader_progress WHERE media_id=?", newId);
            jdbc.update("DELETE FROM playback_ticket WHERE media_id IN (?,?)", oldId, newId);
            // 释放目标路径后复制索引字段，并在同一事务中保留原媒体编号。
            jdbc.update("UPDATE media SET relative_path=? WHERE id=?", "relink:" + UUID.randomUUID(), newId);
            jdbc.update("""
                    UPDATE media SET relative_path=?, (title,format,size_bytes,modified_at,probe_status,metadata_json,
                    available,last_seen_scan,parent_path,file_identity) =
                    (SELECT title,format,size_bytes,modified_at,probe_status,metadata_json,available,last_seen_scan,
                    parent_path,file_identity FROM media WHERE id=?) WHERE id=?
                    """, newPath, newId, oldId);
            jdbc.update("DELETE FROM media WHERE id=?", newId);
        });
    }

    private static ResponseStatusException relinkConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "只能将缺失条目关联到仍在库内的同类文件。请刷新后重试。");
    }

    private MediaItem readItem(ResultSet row, int index) throws SQLException {
        String id = row.getString("id");
        String details = row.getString("metadata_json");
        MediaMetadata metadata = details == null ? null : json.readValue(details, MediaMetadata.class);
        String format = row.getString("format");
        return new MediaItem(id, row.getString("title"), format,
                row.getLong("size_bytes"), row.getLong("modified_at"), row.getString("probe_status"),
                metadata, "/api/media/" + id + "/stream", LibraryFiles.kind(format));
    }

    record AudioReference(String id, String title) {
    }

    record RelinkEntry(String id, String title, String path, String kind) {
    }

    record MediaPage(List<MediaItem> items, long total, int page, int size) {
    }
}
