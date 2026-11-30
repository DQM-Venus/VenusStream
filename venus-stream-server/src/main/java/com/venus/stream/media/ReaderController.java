package com.venus.stream.media;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import static com.venus.stream.media.ReaderContent.error;

@RestController
final class ReaderController {
    private final ReaderContent content;
    private final MediaIndex index;
    private final JdbcTemplate jdbc;

    ReaderController(ReaderContent content, MediaIndex index, JdbcTemplate jdbc) {
        this.content = content;
        this.index = index;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/reader/{id}")
    ResponseEntity<Manifest> manifest(@PathVariable String id) throws IOException {
        var source = content.source(id);
        var item = source.item();
        String mode = item.kind();
        List<ReaderContent.Entry> entries = List.of();
        if (mode.equals("archive")) {
            var archive = content.archive(source);
            if (item.format().equals("cbz") && archive.pages().isEmpty()) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这个漫画包没有可读图片。");
            }
            mode = item.format().equals("cbz") || archive.imageArchive() ? "comic" : "archive";
            entries = archive.entries();
        }
        return noCache(new Manifest(item.id(), item.title(), item.format(), mode, source.revision(), entries));
    }

    @GetMapping("/api/reader/{id}/gallery")
    ResponseEntity<List<GalleryItem>> gallery(@PathVariable String id,
                                              @RequestParam(defaultValue = "name") String sort,
                                              @RequestParam(defaultValue = "asc") String order) throws IOException {
        var source = content.source(id);
        if (!source.item().kind().equals("image")) throw error(HttpStatus.NOT_FOUND, "这不是图片。");
        if (!List.of("name", "modified", "size", "duration").contains(sort) || !List.of("asc", "desc").contains(order)) {
            throw error(HttpStatus.BAD_REQUEST, "图片排序方式无效。");
        }
        String parent = FolderIndex.parentOf(index.findPath(id).orElseThrow());
        var rows = new ArrayList<>(jdbc.query("""
                SELECT m.id,m.title,m.format,m.size_bytes,m.modified_at,f.media_id IS NOT NULL AS favorite
                FROM media m LEFT JOIN media_favorite f ON f.media_id=m.id WHERE m.available=1 AND m.parent_path=?
                """, (row, n) -> new GalleryItem(row.getString("id"), row.getString("title"), row.getString("format"),
                row.getLong("size_bytes"), row.getLong("modified_at"), row.getBoolean("favorite")), parent));
        rows.removeIf(row -> !LibraryFiles.kind(row.format()).equals("image"));
        var names = Comparator.comparing(GalleryItem::title, MediaNames.order());
        Comparator<GalleryItem> key = switch (sort) {
            case "modified" -> Comparator.comparingLong(GalleryItem::modifiedAt);
            case "size" -> Comparator.comparingLong(GalleryItem::sizeBytes);
            case "duration" -> (left, right) -> 0;
            default -> names;
        };
        rows.sort((order.equals("desc") ? key.reversed() : key).thenComparing(names).thenComparing(GalleryItem::id));
        return noCache(rows);
    }

    @GetMapping("/api/reader/{id}/image")
    ResponseEntity<byte[]> image(@PathVariable String id) throws IOException {
        return picture(content.image(content.source(id), null, false));
    }

    @GetMapping("/api/reader/{id}/pages/{pageId}")
    ResponseEntity<byte[]> page(@PathVariable String id, @PathVariable String pageId,
                                @RequestParam(required = false) String revision) throws IOException {
        var source = content.source(id);
        checkRevision(revision, source);
        return picture(content.image(source, pageId, false));
    }

    @GetMapping("/api/reader/{id}/thumbnail")
    ResponseEntity<byte[]> thumbnail(@PathVariable String id) throws IOException {
        return picture(content.image(content.source(id), null, true));
    }

    @GetMapping("/api/reader/{id}/text")
    ResponseEntity<TextChunk> text(@PathVariable String id, @RequestParam(defaultValue = "0") int offset,
                                   @RequestParam(defaultValue = "4096") int limit,
                                   @RequestParam(defaultValue = "") String encoding,
                                   @RequestParam(defaultValue = "") String query,
                                   @RequestParam(required = false) String revision) throws IOException {
        if (offset < 0 || limit < 1 || limit > 16384 || query.length() > 200) {
            throw error(HttpStatus.BAD_REQUEST, "文本位置或查找条件无效。");
        }
        var source = content.source(id);
        checkRevision(revision, source);
        var text = content.text(source, encoding);
        int start = Math.min(offset, text.length());
        if (!query.isBlank()) {
            var matcher = Pattern.compile(Pattern.quote(query), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(text.value());
            boolean found = matcher.find(text.value().offsetByCodePoints(0, start)) || matcher.find(0);
            Integer match = found ? text.value().codePointCount(0, matcher.start()) : null;
            return noCache(new TextChunk("", start, start, text.length(), text.encoding(), match));
        }
        int end = Math.min(start + limit, text.length());
        int from = text.value().offsetByCodePoints(0, start);
        int to = text.value().offsetByCodePoints(from, end - start);
        return noCache(new TextChunk(text.value().substring(from, to), start, end, text.length(), text.encoding(), null));
    }

    @GetMapping("/api/me/reading/{id}")
    ResponseEntity<Position> progress(@PathVariable String id) throws IOException {
        var source = content.source(id);
        var result = jdbc.query("""
                SELECT revision,page_id,text_offset,encoding FROM reader_progress WHERE media_id=? AND revision=?
                """, (row, n) -> new Position(row.getString("revision"), row.getString("page_id"),
                row.getObject("text_offset") == null ? null : row.getInt("text_offset"),
                row.getString("encoding")), id, source.revision());
        return noCache(result.isEmpty() ? new Position(source.revision(), null, null, null) : result.getFirst());
    }

    @PutMapping("/api/me/reading/{id}")
    ResponseEntity<Void> save(@PathVariable String id, @RequestBody Position position) throws IOException {
        var source = content.source(id);
        if (position.revision() == null) throw error(HttpStatus.BAD_REQUEST, "需要提供阅读文件版本。");
        checkRevision(position.revision(), source);
        if (source.item().kind().equals("text")) {
            if (position.pageId() != null || position.offset() == null || position.offset() < 0 ||
                    position.encoding() == null || !ReaderContent.ENCODINGS.contains(position.encoding()) ||
                    position.offset() > content.text(source, position.encoding()).length()) {
                throw error(HttpStatus.BAD_REQUEST, "文本阅读位置无效。");
            }
        } else if (!source.item().kind().equals("archive") || position.offset() != null || position.encoding() != null ||
                position.pageId() == null || content.archive(source).pages().stream().noneMatch(e -> e.id().equals(position.pageId()))) {
            throw error(HttpStatus.BAD_REQUEST, "漫画阅读页无效。");
        }
        jdbc.update("""
                INSERT INTO reader_progress(media_id,revision,page_id,text_offset,encoding,updated_at)
                VALUES (?,?,?,?,?,?) ON CONFLICT(media_id) DO UPDATE SET revision=excluded.revision,
                page_id=excluded.page_id,text_offset=excluded.text_offset,encoding=excluded.encoding,updated_at=excluded.updated_at
                """, id, position.revision(), position.pageId(), position.offset(), position.encoding(), System.currentTimeMillis());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/me/reading")
    ResponseEntity<ReadingList> reading() {
        return noCache(new ReadingList(jdbc.query("""
                SELECT m.id,m.title,m.format,f.media_id IS NOT NULL AS favorite
                FROM reader_progress p JOIN media m ON m.id=p.media_id LEFT JOIN media_favorite f ON f.media_id=m.id
                WHERE m.available=1 AND p.revision=CAST(m.size_bytes AS TEXT)||':'||CAST(m.modified_at AS TEXT)
                ORDER BY p.updated_at DESC,m.id LIMIT 16
                """, (row, n) -> new ReadingItem(row.getString("id"), row.getString("title"),
                LibraryFiles.kind(row.getString("format")), row.getString("format"), row.getBoolean("favorite")))));
    }

    private static void checkRevision(String revision, ReaderContent.Source source) {
        if (revision != null && !revision.equals(source.revision())) {
            throw error(HttpStatus.CONFLICT, "文件已变化，请重新打开阅读器。");
        }
    }

    private static <T> ResponseEntity<T> noCache(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    private static ResponseEntity<byte[]> picture(ReaderContent.ImageData data) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(2)).cachePrivate())
                .contentType(MediaType.parseMediaType(data.type())).body(data.bytes());
    }

    record Manifest(String id, String title, String format, String mode, String revision, List<ReaderContent.Entry> entries) { }
    record GalleryItem(String id, String title, String format, long sizeBytes, long modifiedAt, boolean favorite) { }
    record TextChunk(String text, int offset, int nextOffset, int total, String encoding, Integer matchOffset) { }
    record Position(String revision, String pageId, Integer offset, String encoding) { }
    record ReadingItem(String id, String title, String kind, String format, boolean favorite) { }
    record ReadingList(List<ReadingItem> items) { }
}
