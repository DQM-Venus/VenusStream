package com.venus.stream.media;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class FolderIndex {

    static final String ROOT = "root";

    private final JdbcTemplate jdbc;

    FolderIndex(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    static String parentOf(String relative) {
        Path parent = Path.of(relative).getParent();
        return parent == null ? "" : parent.toString();
    }

    static void remember(JdbcTemplate jdbc, String path, long modifiedAt, String scanId) {
        boolean root = path.isEmpty();
        jdbc.update("""
                INSERT INTO library_folder (id, relative_path, parent_path, name, modified_at, available, last_seen_scan)
                VALUES (?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT(relative_path) DO UPDATE SET modified_at=excluded.modified_at,
                    available=1, last_seen_scan=excluded.last_seen_scan
                """, root ? ROOT : UUID.randomUUID().toString(), path, root ? null : parentOf(path),
                root ? "影片库" : Path.of(path).getFileName().toString(), modifiedAt, scanId);
    }

    void remember(String path, long modifiedAt, String scanId) {
        remember(jdbc, path, modifiedAt, scanId);
    }

    void markMissing(String scanId) {
        jdbc.update("UPDATE library_folder SET available=0 WHERE id<>? AND last_seen_scan<>? AND available=1",
                ROOT, scanId);
    }

    void markMissingUnder(String path, String scanId) {
        String prefix = path + java.io.File.separator;
        jdbc.update("""
                UPDATE library_folder SET available=0 WHERE id<>? AND available=1 AND last_seen_scan<>?
                AND (relative_path=? OR substr(relative_path,1,length(?))=?)
                """, ROOT, scanId, path, prefix, prefix);
    }

    Optional<Folder> find(String id) {
        return load("id", id);
    }

    Optional<Folder> findPath(String relativePath) {
        return load("relative_path", relativePath);
    }

    List<Folder> children(String relativePath) {
        return jdbc.query("""
                SELECT id, relative_path, parent_path, name, modified_at FROM library_folder
                WHERE parent_path=? AND available=1
                """, (row, n) -> new Folder(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getLong(5)), relativePath);
    }

    List<Crumb> breadcrumbs(Folder folder) {
        List<Crumb> crumbs = new ArrayList<>();
        Folder current = folder;
        while (current != null) {
            crumbs.add(new Crumb(current.id(), current.name()));
            String parent = current.parentPath();
            current = parent == null ? null : findPath(parent).orElse(null);
        }
        Collections.reverse(crumbs);
        return crumbs;
    }

    private Optional<Folder> load(String column, String value) {
        return jdbc.query("SELECT id,relative_path,parent_path,name,modified_at FROM library_folder WHERE "
                        + column + "=? AND available=1",
                (row, n) -> new Folder(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getLong(5)), value).stream().findFirst();
    }

    record Folder(String id, String relativePath, String parentPath, String name, long modifiedAt) {
    }

    record Crumb(String id, String name) {
    }
}
