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

/**
 * 阅读器 REST 控制器：为 ZIP/CBZ/EPUB 漫画、单张图片与 TXT/MD 文本提供清单、画廊、页面、缩略图、
 * 文本分块与阅读进度等接口。
 *
 * <p>架构位置：Spring {@code @RestController}；依赖 {@link ReaderContent} 完成全部文件读取（压缩包
 * 解析、图片解码、文本编码探测、缩略图生成），{@link MediaIndex} 由 id 反查库内路径，JdbcTemplate
 * 读写 reader_progress、media、media_favorite 等表。控制器只做参数校验、HTTP 语义与进度版本协调，
 * 不直接访问文件系统。
 *
 * <p>关键设计：所有内容都以 Source.revision（文件大小:修改时间）标识版本。manifest/text/page/
 * progress/save 都围绕 revision 做冲突检测：客户端携带过期 revision 会被 checkRevision 以 409 拒绝，
 * 避免文件被替换后仍按旧页码/偏移继续阅读。页面与压缩包条目用「内部路径派生的 UUID」作 id，
 * 不向客户端暴露真实路径。
 *
 * <p>约束：文本分块对 offset/limit/query 长度设上限防 DoS；图片响应可短时私有缓存、其余一律
 * no-store；进度以 media_id 为唯一键 upsert，本类未附加方法级鉴权注解、沿用全局安全配置；
 * 失败统一经 ReaderContent.error 转成 ResponseStatusException。
 */
@RestController
final class ReaderController {
    /** 阅读内容服务：压缩包/图片/文本的读取与解析，所有文件访问都委托给它。 */
    private final ReaderContent content;
    /** 媒体索引：由 id 反查库内相对路径（画廊查询父目录时使用）。 */
    private final MediaIndex index;
    /** 数据库模板：查询画廊、阅读进度与收藏状态，并写入阅读进度。 */
    private final JdbcTemplate jdbc;

    /**
     * 构造注入阅读内容服务、媒体索引与数据库模板。
     * @param content 阅读内容读取服务。
     * @param index 媒体索引。
     * @param jdbc 数据库访问模板。
     */
    ReaderController(ReaderContent content, MediaIndex index, JdbcTemplate jdbc) {
        this.content = content;
        this.index = index;
        this.jdbc = jdbc;
    }

    /**
     * GET /api/reader/{id}：返回阅读器清单（标题、格式、模式、版本与条目列表）。
     *
     * <p>archive 类型会先读取压缩包：CBZ 或 EPUB 缺少可读漫画页时返回 422；纯图片包和图片型 EPUB 使用漫画模式，
     * 混合内容判为 archive 先展示内部目录。mode 决定前端用哪种浏览方式。
     *
     * <p>鉴权：沿用全局安全配置（本类无方法级鉴权注解）；幂等性：GET 只读、可重复调用。
     *
     * @param id 阅读文件媒体 id。
     * @return 200 OK + Manifest（含供后续请求校验的 revision），no-store。
     * @throws ResponseStatusException 404：id 不可读或文件已移动；422：漫画包没有可读图片页或格式无效。
     */
    @GetMapping("/api/reader/{id}")
    ResponseEntity<Manifest> manifest(@PathVariable String id) throws IOException {
        // 解析出 Source（含 revision=文件大小:修改时间），是后续所有版本校验的基准。
        var source = content.source(id);
        var item = source.item();
        String mode = item.kind();
        List<ReaderContent.Entry> entries = List.of();
        // 压缩包需先扫描内部条目：据此判定漫画模式与可展示的页面列表。
        if (mode.equals("archive")) {
            var archive = content.archive(source);
            // CBZ 约定必为漫画，若没有任何可读图片则直接拒绝，避免打开空包。
            if (item.format().equals("cbz") && archive.pages().isEmpty()) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这个漫画包没有可读图片。");
            }
            // 纯图片包、CBZ 与图片型 EPUB 连续翻页；混合 ZIP 先展示内部目录。
            mode = item.format().equals("cbz") || archive.imageArchive() ? "comic" : "archive";
            entries = archive.entries();
        }
        // revision 随清单下发，客户端在 page/text/progress/save 中回传以做冲突检测。
        return noCache(new Manifest(item.id(), item.title(), item.format(), mode, source.revision(), entries));
    }

    /**
     * GET /api/reader/{id}/gallery：列出同一文件夹下所有图片，供阅读器画廊切换。
     *
     * <p>鉴权：沿用全局安全配置（本类无方法级鉴权注解）；幂等性：GET 只读、可重复调用。
     *
     * @param id 当前图片媒体 id，用于取其父目录。
     * @param sort 排序键，取值 name/modified/size/duration，默认 name。
     * @param order 排序方向 asc/desc，默认 asc。
     * @return 200 OK + 图片列表，no-store。
     * @throws ResponseStatusException 404：id 不是图片；400：排序键或方向非法。
     */
    @GetMapping("/api/reader/{id}/gallery")
    ResponseEntity<List<GalleryItem>> gallery(@PathVariable String id,
                                              @RequestParam(defaultValue = "name") String sort,
                                              @RequestParam(defaultValue = "asc") String order) throws IOException {
        var source = content.source(id);
        // 画廊仅对单张图片有意义，其余类型直接 404。
        if (!source.item().kind().equals("image")) throw error(HttpStatus.NOT_FOUND, "这不是图片。");
        // 排序键与方向都取自白名单，防止任意字符串进入比较器或 SQL。
        if (!List.of("name", "modified", "size", "duration").contains(sort) || !List.of("asc", "desc").contains(order)) {
            throw error(HttpStatus.BAD_REQUEST, "图片排序方式无效。");
        }
        String parent = FolderIndex.parentOf(index.findPath(id).orElseThrow());
        // 从 media 表取同父目录且 available 的条目，左连收藏表标记 favorite；parent 参数化防注入。
        var rows = new ArrayList<>(jdbc.query("""
                SELECT m.id,m.title,m.format,m.size_bytes,m.modified_at,f.media_id IS NOT NULL AS favorite
                FROM media m LEFT JOIN media_favorite f ON f.media_id=m.id WHERE m.available=1 AND m.parent_path=?
                """, (row, n) -> new GalleryItem(row.getString("id"), row.getString("title"), row.getString("format"),
                row.getLong("size_bytes"), row.getLong("modified_at"), row.getBoolean("favorite")), parent));
        // 只保留被 LibraryFiles.kind 判定为 image 的行，剔除同目录的音视频/文本。
        rows.removeIf(row -> !LibraryFiles.kind(row.format()).equals("image"));
        var names = Comparator.comparing(GalleryItem::title, MediaNames.order());
        // duration 对图片无意义，用恒 0 比较器保持输入顺序；其余按对应数值或自然名称排序。
        Comparator<GalleryItem> key = switch (sort) {
            case "modified" -> Comparator.comparingLong(GalleryItem::modifiedAt);
            case "size" -> Comparator.comparingLong(GalleryItem::sizeBytes);
            case "duration" -> (left, right) -> 0;
            default -> names;
        };
        // 主排序（desc 时反转）后再以名称、id 兜底，保证结果顺序稳定可复现。
        rows.sort((order.equals("desc") ? key.reversed() : key).thenComparing(names).thenComparing(GalleryItem::id));
        return noCache(rows);
    }

    /**
     * GET /api/reader/{id}/image：返回单张图片的原始字节。
     *
     * <p>鉴权：沿用全局安全配置；幂等性：GET 只读、可重复调用。
     *
     * @param id 图片媒体 id。
     * @return 200 OK + 图片字节，Content-Type 按文件头判定，私有缓存 2 分钟。
     * @throws ResponseStatusException 404/422：文件不可读、过大或图片损坏。
     */
    @GetMapping("/api/reader/{id}/image")
    ResponseEntity<byte[]> image(@PathVariable String id) throws IOException {
        return picture(content.image(content.source(id), null, false));
    }

    /**
     * GET /api/reader/{id}/pages/{pageId}：返回漫画/压缩包中某一页的图片字节。
     *
     * <p>pageId 是内部条目路径派生的 UUID，不是路径本身；命中与否由 ReaderContent 在合法页面列表里
     * 查找，客户端无法借它读取包内任意文件。携带的 revision 会先做冲突检测。
     *
     * <p>鉴权：沿用全局安全配置；幂等性：GET 只读、可重复调用。
     *
     * @param id 阅读文件媒体 id。
     * @param pageId 页面 UUID，来自 manifest 的 entries。
     * @param revision 可选版本号，与当前 Source.revision 不符时返回 409。
     * @return 200 OK + 该页图片字节，私有缓存 2 分钟。
     * @throws ResponseStatusException 404：页面不存在；409：文件已变化；422：图片损坏或过大。
     */
    @GetMapping("/api/reader/{id}/pages/{pageId}")
    ResponseEntity<byte[]> page(@PathVariable String id, @PathVariable String pageId,
                                @RequestParam(required = false) String revision) throws IOException {
        var source = content.source(id);
        // 先校验版本：文件被替换后旧 pageId 可能失效，过期请求直接 409。
        checkRevision(revision, source);
        return picture(content.image(source, pageId, false));
    }

    /**
     * GET /api/reader/{id}/thumbnail：返回封面或首页缩略图（JPEG）。
     *
     * <p>鉴权：沿用全局安全配置；幂等性：GET 只读、可重复调用。
     *
     * @param id 阅读文件媒体 id。
     * @return 200 OK + 缩略图字节（image/jpeg）；无合适封面时回退首图或原图。
     * @throws ResponseStatusException 404/422：找不到图片或无法解码。
     */
    @GetMapping("/api/reader/{id}/thumbnail")
    ResponseEntity<byte[]> thumbnail(@PathVariable String id) throws IOException {
        return picture(content.image(content.source(id), null, true));
    }

    /**
     * GET /api/reader/{id}/text：按 Unicode 码点分块返回文本，或只返回查找命中位置。
     *
     * <p>offset/limit 以「码点数」而非字节或 char 计，配合 offsetByCodePoints 正确处理增补字符；
     * limit 上限 16384、query 上限 200 字符，防一次拉取过大或构造超长正则。带 query 时大小写不敏感
     * 查找，先从 start 之后找、找不到再从头环绕，此时不返回正文、命中位置放在 matchOffset。
     * 编码可显式指定（须在 ReaderContent.ENCODINGS 内），否则由内容探测。
     *
     * <p>鉴权：沿用全局安全配置；幂等性：GET 只读、可重复调用。
     *
     * @param id 文本媒体 id。
     * @param offset 起始码点偏移，默认 0，须 ≥0。
     * @param limit 本块最大码点数，默认 4096，范围 [1,16384]。
     * @param encoding 可选编码名，空串表示自动探测。
     * @param query 可选查找串（≤200 字符），非空时只返回命中位置不返回正文。
     * @param revision 可选版本号，与当前不一致返回 409。
     * @return 200 OK + TextChunk（本块文本、起止/总码点数、编码、命中偏移），no-store。
     * @throws ResponseStatusException 400：offset/limit/query 越界；404/422：非文本或编码无法识别；409：版本冲突。
     */
    @GetMapping("/api/reader/{id}/text")
    ResponseEntity<TextChunk> text(@PathVariable String id, @RequestParam(defaultValue = "0") int offset,
                                   @RequestParam(defaultValue = "4096") int limit,
                                   @RequestParam(defaultValue = "") String encoding,
                                   @RequestParam(defaultValue = "") String query,
                                   @RequestParam(required = false) String revision) throws IOException {
        // 边界校验：限制单块码点数与查找串长度，防止一次拉全文件或超长正则拖垮服务。
        if (offset < 0 || limit < 1 || limit > 16384 || query.length() > 200) {
            throw error(HttpStatus.BAD_REQUEST, "文本位置或查找条件无效。");
        }
        var source = content.source(id);
        // 文本也做版本校验，避免文件改写后按旧偏移继续读。
        checkRevision(revision, source);
        // 读取并按指定/探测编码解码全文，返回整体码点长度。
        var text = content.text(source, encoding);
        // offset 超过总长时钳到末尾，返回空块而非报错。
        int start = Math.min(offset, text.length());
        // 查找模式：大小写/Unicode 不敏感，先找 start 之后、找不到再从开头环绕。
        if (!query.isBlank()) {
            // Pattern.quote 把查询串当字面量，避免用户输入被当成正则注入。
            var matcher = Pattern.compile(Pattern.quote(query), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                    .matcher(text.value());
            boolean found = matcher.find(text.value().offsetByCodePoints(0, start)) || matcher.find(0);
            // 命中位置换算成码点偏移返回；本块不返回正文。
            Integer match = found ? text.value().codePointCount(0, matcher.start()) : null;
            return noCache(new TextChunk("", start, start, text.length(), text.encoding(), match));
        }
        // 本块结束码点，钳在总长内。
        int end = Math.min(start + limit, text.length());
        // 码点偏移 → UTF-16 char 下标，避免把代理对从中间截断。
        int from = text.value().offsetByCodePoints(0, start);
        // 同理换算结束下标，substring 后即为完整码点序列。
        int to = text.value().offsetByCodePoints(from, end - start);
        return noCache(new TextChunk(text.value().substring(from, to), start, end, text.length(), text.encoding(), null));
    }

    /**
     * GET /api/me/reading/{id}：读取当前文件的阅读进度，仅当 revision 匹配时返回已存记录。
     *
     * <p>SQL 以 media_id + revision 联合过滤：文件变化后旧进度自动作废，返回带当前 revision 的
     * 空位置，前端据此从头开始。
     *
     * <p>鉴权：路径含 /me 语义但本类未声明方法级鉴权注解，沿用全局安全配置；幂等性：GET 只读。
     *
     * @param id 阅读文件媒体 id。
     * @return 200 OK + Position（无记录时为当前 revision 的空位置），no-store。
     */
    @GetMapping("/api/me/reading/{id}")
    ResponseEntity<Position> progress(@PathVariable String id) throws IOException {
        var source = content.source(id);
        // 以 media_id + 当前 revision 联合查询：版本不符即视为无进度。
        var result = jdbc.query("""
                SELECT revision,page_id,text_offset,encoding FROM reader_progress WHERE media_id=? AND revision=?
                """, (row, n) -> new Position(row.getString("revision"), row.getString("page_id"),
                row.getObject("text_offset") == null ? null : row.getInt("text_offset"),
                row.getString("encoding")), id, source.revision());
        // 无记录时返回带当前 revision 的空位置，让前端从起点开始。
        return noCache(result.isEmpty() ? new Position(source.revision(), null, null, null) : result.getFirst());
    }

    /**
     * PUT /api/me/reading/{id}：保存或更新阅读进度（按 media_id upsert）。
     *
     * <p>版本化冲突检测：position.revision 必填且必须等于当前 Source.revision，否则 409；文本进度
     * 校验 offset/encoding 合法性，漫画进度校验 pageId 必须存在于当前包页面列表。SQL 用
     * ON CONFLICT(media_id) DO UPDATE 实现幂等 upsert，重复提交同一内容结果一致。
     *
     * <p>鉴权：沿用全局安全配置（本类无方法级鉴权注解）。
     *
     * @param id 阅读文件媒体 id。
     * @param position 进度体：revision 必填；文本带 offset/encoding，漫画带 pageId。
     * @return 204 No Content。
     * @throws ResponseStatusException 400：revision 缺失或进度字段不合法；409：版本冲突。
     */
    @PutMapping("/api/me/reading/{id}")
    ResponseEntity<Void> save(@PathVariable String id, @RequestBody Position position) throws IOException {
        var source = content.source(id);
        // revision 必填：没有版本号就无法判断进度是否对应当前文件。
        if (position.revision() == null) throw error(HttpStatus.BAD_REQUEST, "需要提供阅读文件版本。");
        // 提交的版本与文件当前版本不符 → 409，防止旧端覆盖新进度。
        checkRevision(position.revision(), source);
        // 文本进度：offset 须在 [0, 文本长度]、encoding 须在白名单内，且不带 pageId。
        if (source.item().kind().equals("text")) {
            if (position.pageId() != null || position.offset() == null || position.offset() < 0 ||
                    position.encoding() == null || !ReaderContent.ENCODINGS.contains(position.encoding()) ||
                    position.offset() > content.text(source, position.encoding()).length()) {
                throw error(HttpStatus.BAD_REQUEST, "文本阅读位置无效。");
            }
        // 漫画进度：仅 archive 允许，必须带 pageId 且命中当前包页面，不带 offset/encoding。
        } else if (!source.item().kind().equals("archive") || position.offset() != null || position.encoding() != null ||
                position.pageId() == null || content.archive(source).pages().stream().noneMatch(e -> e.id().equals(position.pageId()))) {
            throw error(HttpStatus.BAD_REQUEST, "漫画阅读页无效。");
        }
        // 按 media_id upsert（ON CONFLICT DO UPDATE），同一媒体只保留一条最新进度。
        jdbc.update("""
                INSERT INTO reader_progress(media_id,revision,page_id,text_offset,encoding,updated_at)
                VALUES (?,?,?,?,?,?) ON CONFLICT(media_id) DO UPDATE SET revision=excluded.revision,
                page_id=excluded.page_id,text_offset=excluded.text_offset,encoding=excluded.encoding,updated_at=excluded.updated_at
                """, id, position.revision(), position.pageId(), position.offset(), position.encoding(), System.currentTimeMillis());
        return ResponseEntity.noContent().build();
    }

    /**
     * GET /api/me/reading：列出最近继续阅读的条目（最多 16 条）。
     *
     * <p>SQL 用 p.revision = size_bytes:modified_at 过滤，只保留与当前文件版本一致的进度，
     * 文件被替换后的旧记录不会出现在列表里；按 updated_at 倒序。
     *
     * <p>鉴权：沿用全局安全配置；幂等性：GET 只读。
     *
     * @return 200 OK + ReadingList，no-store。
     */
    @GetMapping("/api/me/reading")
    ResponseEntity<ReadingList> reading() {
        // 用 SQL 里的 revision 拼接过滤掉版本过期的进度；LIMIT 16 控制列表大小。
        return noCache(new ReadingList(jdbc.query("""
                SELECT m.id,m.title,m.format,f.media_id IS NOT NULL AS favorite
                FROM reader_progress p JOIN media m ON m.id=p.media_id LEFT JOIN media_favorite f ON f.media_id=m.id
                WHERE m.available=1 AND p.revision=CAST(m.size_bytes AS TEXT)||':'||CAST(m.modified_at AS TEXT)
                ORDER BY p.updated_at DESC,m.id LIMIT 16
                """, (row, n) -> new ReadingItem(row.getString("id"), row.getString("title"),
                LibraryFiles.kind(row.getString("format")), row.getString("format"), row.getBoolean("favorite")))));
    }

    /**
     * 校验客户端携带的 revision 是否与当前文件版本一致。
     *
     * @param revision 客户端版本，可为 null（不校验，兼容不带版本的旧请求）。
     * @param source 当前文件 Source，提供基准 revision。
     * @throws ResponseStatusException 409：revision 非 null 且与当前版本不符。
     */
    private static void checkRevision(String revision, ReaderContent.Source source) {
        // null 表示客户端未带版本，跳过校验；不一致说明文件已变化，需重新打开阅读器。
        if (revision != null && !revision.equals(source.revision())) {
            throw error(HttpStatus.CONFLICT, "文件已变化，请重新打开阅读器。");
        }
    }

    /**
     * 构造 200 OK + Cache-Control: no-store 的响应，用于清单、文本、进度等易变数据。
     *
     * @param data 响应体。
     * @param <T> 响应体类型。
     * @return 带 no-store 的 ResponseEntity。
     */
    private static <T> ResponseEntity<T> noCache(T data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    /**
     * 构造图片响应：200 OK、私有缓存 2 分钟，Content-Type 由图片字节头判定。
     *
     * @param data 图片字节与 MIME 类型。
     * @return 可短时私有缓存的图片响应。
     */
    private static ResponseEntity<byte[]> picture(ReaderContent.ImageData data) {
        // 图片可短时私有缓存（内容随 revision/路径变化），避免阅读器翻页反复回源；类型由 imageType 探测得到。
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(2)).cachePrivate())
                .contentType(MediaType.parseMediaType(data.type())).body(data.bytes());
    }

    /** 阅读器清单：id、标题、格式、模式（image/comic/archive/text）、版本、内部条目列表。 */
    record Manifest(String id, String title, String format, String mode, String revision, List<ReaderContent.Entry> entries) { }
    /** 画廊条目：id、标题、格式、字节大小、修改时间(epoch 毫秒)、是否收藏。 */
    record GalleryItem(String id, String title, String format, long sizeBytes, long modifiedAt, boolean favorite) { }
    /** 文本分块：正文、起始码点、下一块起点(end)、总码点数、编码、查找命中码点偏移（可为 null）。 */
    record TextChunk(String text, int offset, int nextOffset, int total, String encoding, Integer matchOffset) { }
    /** 阅读进度：文件版本、漫画页 id（文本为 null）、文本码点偏移（漫画为 null）、文本编码。 */
    record Position(String revision, String pageId, Integer offset, String encoding) { }
    /** 继续阅读条目：id、标题、类别、格式、是否收藏。 */
    record ReadingItem(String id, String title, String kind, String format, boolean favorite) { }
    /** 继续阅读列表，最多 16 条。 */
    record ReadingList(List<ReadingItem> items) { }
}
