package com.venus.stream.media;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class CatalogController {

    private static final String MEDIA_ROWS = """
            SELECT m.id,m.title,m.format,m.modified_at,m.size_bytes,m.parent_path,
                json_extract(m.metadata_json,'$.durationSeconds') AS duration,
                json_extract(m.metadata_json,'$.width') AS width,
                json_extract(m.metadata_json,'$.height') AS height,
                f.media_id IS NOT NULL AS favorite,
                p.position_ms AS position,p.watched AS watched
            FROM media m LEFT JOIN media_favorite f ON f.media_id=m.id
                LEFT JOIN media_progress p ON p.media_id=m.id
            WHERE m.available=1
            """;

    private final JdbcTemplate jdbc;
    private final FolderIndex folders;
    private final StorageService storage;

    CatalogController(JdbcTemplate jdbc, FolderIndex folders, StorageService storage) {
        this.jdbc = jdbc;
        this.folders = folders;
        this.storage = storage;
    }

    @GetMapping("/api/folders/{id}")
    CatalogPage browse(@PathVariable String id,
                       @RequestParam(defaultValue = "name") String sort,
                       @RequestParam(defaultValue = "asc") String order,
                       @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "24") int size,
                       @RequestParam(defaultValue = "false") boolean includeReadable,
                       HttpServletRequest request) {
        FolderIndex.Folder folder = folders.find(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这个文件夹。"));
        List<Entry> entries = new ArrayList<>();
        for (FolderIndex.Folder child : folders.children(folder.relativePath())) {
            entries.add(new Entry(child.id(), child.name(), "folder", null, child.modifiedAt(), null,
                    null, null, null, false, null, false, List.of()));
        }
        entries.addAll(jdbc.query(MEDIA_ROWS + legacyFilter(includeReadable) + " AND m.parent_path=?",
                this::readMedia, folder.relativePath()));
        return page(entries, sort, order, page, size, folders.breadcrumbs(folder),
                storage.canWrite(folder), AppSecurity.local(request) && !id.equals(FolderIndex.ROOT), false);
    }

    @GetMapping("/api/catalog")
    CatalogPage search(@RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "name") String sort,
                       @RequestParam(defaultValue = "asc") String order,
                       @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "24") int size,
                       @RequestParam(defaultValue = "false") boolean includeReadable) {
        List<Entry> entries = jdbc.query(MEDIA_ROWS + legacyFilter(includeReadable) + " AND instr(lower(m.title),lower(?)) > 0",
                this::readMedia, q.strip());
        return page(entries, sort, order, page, size, List.of(), false, false, true);
    }

    private static String legacyFilter(boolean includeReadable) {
        return includeReadable ? "" : " AND " + LibraryFiles.audiovisualSql("m.format");
    }

    private Entry readMedia(ResultSet row, int number) throws SQLException {
        String format = row.getString("format");
        return new Entry(row.getString("id"), row.getString("title"), LibraryFiles.kind(format), format,
                row.getLong("modified_at"), row.getLong("size_bytes"), numeric(row, "duration"),
                integer(row, "width"), integer(row, "height"),
                row.getBoolean("favorite"), longNumber(row, "position"),
                row.getBoolean("watched"), List.of(new FolderIndex.Crumb("", row.getString("parent_path"))));
    }

    private static Integer integer(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.intValue();
    }

    private static Long longNumber(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.longValue();
    }

    private static Double numeric(ResultSet row, String key) throws SQLException {
        Number number = (Number) row.getObject(key);
        return number == null ? null : number.doubleValue();
    }

    private CatalogPage page(List<Entry> entries, String sort, String order, int page, int size,
                             List<FolderIndex.Crumb> breadcrumbs, boolean writable, boolean canSetScope,
                             boolean includePath) {
        if (page < 0 || size < 1 || size > 100 || !List.of("asc", "desc").contains(order)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页或排序参数无效。");
        }
        Comparator<Entry> names = Comparator.comparing(Entry::title, MediaNames.order());
        boolean descending = order.equals("desc");
        Comparator<Entry> compare = switch (sort) {
            case "name" -> descending ? names.reversed() : names;
            case "modified" -> numericOrder(Entry::modifiedAt, descending);
            case "size" -> numericOrder(Entry::sizeBytes, descending);
            case "duration" -> numericOrder(Entry::durationSeconds, descending);
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持所选排序方式。");
        };
        entries.sort(Comparator.comparing(Entry::isMedia)
                .thenComparing((first, second) -> !first.isMedia() && !second.isMedia()
                        && (sort.equals("size") || sort.equals("duration")) ? 0 : compare.compare(first, second))
                .thenComparing(names).thenComparing(Entry::id));
        int start = (int) Math.min((long) page * size, entries.size());
        List<Entry> window = entries.subList(start, Math.min(start + size, entries.size())).stream()
                .map(item -> item.withPath(includePath && item.isMedia()
                        ? folders.findPath(item.path().getFirst().name()).map(folders::breadcrumbs).orElse(List.of())
                        : List.of())).toList();
        return new CatalogPage(window, entries.size(), page, size, breadcrumbs, writable, canSetScope);
    }

    private static <T extends Comparable<? super T>> Comparator<Entry> numericOrder(
            java.util.function.Function<Entry, T> value, boolean descending) {
        Comparator<T> numbers = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
        return Comparator.comparing(value, Comparator.nullsLast(numbers));
    }

    record Entry(String id, String title, String kind, String format, long modifiedAt, Long sizeBytes,
                 Double durationSeconds, Integer width, Integer height, boolean favorite, Long positionMs,
                 boolean watched, List<FolderIndex.Crumb> path) {

        boolean isMedia() {
            return !kind.equals("folder");
        }

        Entry withPath(List<FolderIndex.Crumb> breadcrumbs) {
            return new Entry(id,title,kind,format,modifiedAt,sizeBytes,durationSeconds,width,height,
                    favorite,positionMs,watched,breadcrumbs);
        }
    }

    record CatalogPage(List<Entry> items, int total, int page, int size, List<FolderIndex.Crumb> breadcrumbs,
                       boolean writable, boolean canSetScope) {
    }
}
