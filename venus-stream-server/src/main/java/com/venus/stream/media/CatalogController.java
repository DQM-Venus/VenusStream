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

/**
 * 媒体目录浏览与全库检索的 REST 控制器，处于「Web/安卓 HTTP 接口 → 目录索引 / 媒体库」的读边界。
 * 协作类：JdbcTemplate 查询 media 并左连收藏、进度；FolderIndex 提供目录树、面包屑及 id 到相对路径的映射；
 * StorageService 判定目录可写性；LibraryFiles 提供格式到类型、音视频白名单；MediaNames 提供名称自然排序；AppSecurity 判定本机请求。
 * 设计取舍：目录与媒体是两套数据——子目录来自 FolderIndex 索引（故空目录仍可显示并可进入），媒体行来自 media 表按 parent_path 关联；
 * 浏览时把两类条目合并为一个列表，在 JVM 内统一排序、分页，而非下推到 SQL。这样既能保留空目录、支持中文与数字自然序，
 * 又使排序字段与方向只经白名单映射为内存 Comparator、绝不拼接进 SQL，从根源消除注入面；代价是命中结果需全量载入内存。
 * 并发与幂等：本类只读，天然幂等、无需同步；同一份收藏与进度被网页与安卓共享，一致性由 media_id 单行语义与 PersonalController 的 event_seq 机制保证。
 */
@RestController
class CatalogController {

    /**
     * 媒体行基础查询：以 media 为主表，左连收藏（favorite）与进度（position/watched），并从 metadata_json 抽取时长、宽、高。
     * 固定条件 m.available=1 只取仍可用的媒体；不带排序与分页，二者统一交给 page() 在内存完成。
     * 这是可拼接的 SQL 前缀：调用方再追加格式白名单与 parent_path 或标题条件，故列名一律带 m. 别名以适配 LEFT JOIN。
     */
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

    /** 执行媒体、收藏、进度 SQL 的 Spring JDBC 模板，本类内只读使用。 */
    private final JdbcTemplate jdbc;
    /** 目录树索引：负责 id 到相对路径映射、子目录枚举与面包屑生成，是「空目录仍显示」的关键。 */
    private final FolderIndex folders;
    /** 存储层服务：以 canWrite(folder) 判定目录是否可写，决定响应里的 writable 标志。 */
    private final StorageService storage;

    /**
     * 构造器注入三个依赖，由 Spring 容器调用；控制器不持有请求态，可被多线程并发调用而无需同步。
     * @param jdbc 只读 JDBC 模板
     * @param folders 目录树索引
     * @param storage 存储层，用于判定目录可写性
     */
    CatalogController(JdbcTemplate jdbc, FolderIndex folders, StorageService storage) {
        this.jdbc = jdbc;
        this.folders = folders;
        this.storage = storage;
    }

    /**
     * 按目录树浏览单个文件夹，返回「子目录 加 该目录下媒体」的混合分页列表。
     * HTTP：GET /api/folders/{id}，成功 200，响应体为 CatalogPage；文件夹不存在时 404，分页或排序参数非法时 400。
     * 鉴权：读本身无需鉴权（私人库内共享）；仅当请求来自本机且非根目录时 canSetScope 才为 true，供前端决定是否放行「设置范围」入口。
     * 幂等性：纯读接口，重复调用结果一致；writable 由 StorageService.canWrite 实时判定，不随请求变化。
     * @param id 目录在 FolderIndex 中的标识，经 find 映射为 relativePath；等于 ROOT 时为整库根，禁止设置范围
     * @param sort 排序字段白名单 name/modified/size/duration，默认 name，其余值返回 400
     * @param order 排序方向白名单 asc/desc，默认 asc，其余值返回 400
     * @param page 页码从 0 起，必须大于等于 0，越界时返回空窗口而非报错
     * @param size 每页条数，范围 1 到 100，默认 24，越界返回 400
     * @param includeReadable 为 true 时放宽到所有可读格式（含字幕、图片等），为 false 时仅保留音视频
     * @param request 用于判定是否本机请求（AppSecurity.local），以决定 canSetScope
     * @return 当前页条目、过滤前总数、面包屑及 writable 与 canSetScope 标志
     */
    @GetMapping("/api/folders/{id}")
    CatalogPage browse(@PathVariable String id,
                       @RequestParam(defaultValue = "name") String sort,
                       @RequestParam(defaultValue = "asc") String order,
                       @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "24") int size,
                       @RequestParam(defaultValue = "false") boolean includeReadable,
                       HttpServletRequest request) {
        // id 只是目录树里的稳定标识，媒体表存的是相对路径；先经 find 映射出 Folder 再取 relativePath 作为查询键。
        // 找不到即 404，避免把未知 id 当成空目录静默返回。
        FolderIndex.Folder folder = folders.find(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到这个文件夹。"));
        // 同一个列表混合两类条目：目录（folder）与媒体，后续统一排序、统一分页。
        List<Entry> entries = new ArrayList<>();
        // 子目录取自 FolderIndex 索引而非 media 表，因此即便目录下没有任何媒体（甚至无子项）也会生成 folder 条目，
        // 保证浏览时能看见并进入空目录；目录条目的 size、duration 等字段留空。
        for (FolderIndex.Folder child : folders.children(folder.relativePath())) {
            entries.add(new Entry(child.id(), child.name(), "folder", null, child.modifiedAt(), null,
                    null, null, null, false, null, false, List.of()));
        }
        // 用 relativePath 精确绑定 m.parent_path，实现「只看当前目录」；格式白名单由 legacyFilter 按 includeReadable 追加，
        // 媒体行只补进同一列表，不参与目录枚举。
        entries.addAll(jdbc.query(MEDIA_ROWS + legacyFilter(includeReadable) + " AND m.parent_path=?",
                this::readMedia, folder.relativePath()));
        // 三个标志来源不同：writable 取自 StorageService.canWrite(folder)；canSetScope 要求本机请求且非根目录（避免远程改整库作用域）；
        // includeReadable 是本次请求参数。目录浏览已有面包屑，故 includePath=false，无需为每条媒体回填路径。
        return page(entries, sort, order, page, size, folders.breadcrumbs(folder),
                storage.canWrite(folder), AppSecurity.local(request) && !id.equals(FolderIndex.ROOT), false);
    }

    /**
     * 全库标题检索：跨所有目录模糊匹配媒体标题，返回分页列表（不含目录条目）。
     * HTTP：GET /api/catalog，成功 200，响应体为 CatalogPage；分页或排序参数非法时 400。
     * 鉴权：只读接口无需鉴权；结果恒为 writable=false、canSetScope=false，即搜索视图不开放任何写操作。
     * 幂等性：纯读接口，重复调用结果一致。
     * 与目录浏览的差异：此处用 instr(lower(title),lower(q)) 做全库子串匹配而非 parent_path 限定，且不枚举子目录；
     * 因命中可能分散在各目录，includePath=true，会为每条媒体回填面包屑路径以便定位。
     * @param q 标题关键词，strip 后做大小写不敏感的子串匹配；空串会匹配全部媒体
     * @param sort 排序字段白名单 name/modified/size/duration，默认 name
     * @param order 排序方向白名单 asc/desc，默认 asc
     * @param page 页码从 0 起，必须大于等于 0
     * @param size 每页条数，范围 1 到 100，默认 24
     * @param includeReadable 为 true 时放宽到所有可读格式，为 false 时仅保留音视频
     * @return 命中媒体的当前页、过滤前总数及空面包屑
     */
    @GetMapping("/api/catalog")
    CatalogPage search(@RequestParam(defaultValue = "") String q,
                       @RequestParam(defaultValue = "name") String sort,
                       @RequestParam(defaultValue = "asc") String order,
                       @RequestParam(defaultValue = "0") int page,
                       @RequestParam(defaultValue = "24") int size,
                       @RequestParam(defaultValue = "false") boolean includeReadable) {
        // 全库检索：instr 加 lower 实现大小写不敏感的子串匹配，条件里不含 parent_path，故命中可来自任意目录。
        // q.strip() 去首尾空白；若为空串，instr 对空串恒大于 0，等价于不过滤，会返回全部可用媒体。
        List<Entry> entries = jdbc.query(MEDIA_ROWS + legacyFilter(includeReadable) + " AND instr(lower(m.title),lower(?)) > 0",
                this::readMedia, q.strip());
        // 无面包屑、不可写、不可设置范围；includePath=true 让 page() 按命中媒体的 parent_path 回填各自路径。
        return page(entries, sort, order, page, size, List.of(), false, false, true);
    }

    /**
     * 生成格式白名单 SQL 片段，决定结果是否只保留音视频。
     * @param includeReadable true 时返回空串（不加过滤，暴露字幕、图片、nfo 等可读文件），false 时追加音视频白名单条件
     * @return 可直接拼在基础 SQL 之后的 AND 片段或空串
     */
    private static String legacyFilter(boolean includeReadable) {
        // 以 AND 起头，接在 MEDIA_ROWS 已有的 WHERE m.available=1 之后；列名用 m.format 带表别名以适配 LEFT JOIN。
        // 白名单由 LibraryFiles 按固定扩展名集合生成，不接受任何外部输入，故拼接无注入风险。
        return includeReadable ? "" : " AND " + LibraryFiles.audiovisualSql("m.format");
    }

    /**
     * 把一行媒体查询结果映射为 Entry，供 JdbcTemplate 作为 RowMapper 回调。
     * @param row 结果集游标；favorite、position、watched 来自 LEFT JOIN，缺失时分别为 false 与 NULL
     * @param number 当前行号，未使用，仅为满足 RowMapper 签名
     * @return 填充好的 Entry；其 path 先用 parent_path 占位，稍后由 page() 按需回填完整面包屑
     * @throws SQLException 读取列或 JSON 抽取结果时由 JDBC 驱动抛出
     */
    private Entry readMedia(ResultSet row, int number) throws SQLException {
        String format = row.getString("format");
        // kind 由 format 推导（folder 之外的音视频、图片等类型），把分类逻辑收敛在服务端，前端只管展示。
        return new Entry(row.getString("id"), row.getString("title"), LibraryFiles.kind(format), format,
                row.getLong("modified_at"), row.getLong("size_bytes"), numeric(row, "duration"),
                integer(row, "width"), integer(row, "height"),
                row.getBoolean("favorite"), longNumber(row, "position"),
                // 先用 parent_path 构造单个占位 Crumb：搜索场景下 page() 会据此反查并替换为完整面包屑，目录浏览场景则丢弃。
                row.getBoolean("watched"), List.of(new FolderIndex.Crumb("", row.getString("parent_path"))));
    }

    /** null 安全地取 int 列：json_extract 的 width、height 在元数据缺失时为 NULL，getObject 返回 null 时不可直接拆箱。 */
    private static Integer integer(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.intValue();
    }

    /** null 安全地取 long 列：LEFT JOIN 无进度行时 position 为 NULL，需保留可空语义而非当作 0。 */
    private static Long longNumber(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.longValue();
    }

    /** null 安全地取 double 列：durationSeconds 缺失时返回 null，供后续 nullsLast 排序兜底。 */
    private static Double numeric(ResultSet row, String key) throws SQLException {
        Number number = (Number) row.getObject(key);
        return number == null ? null : number.doubleValue();
    }

    /**
     * 统一的分页与排序装配：对「目录加媒体」混合列表做白名单排序、切片，并按需回填路径。
     * 排序字段与方向都不拼接进 SQL：sort 经 switch 白名单映射为内存 Comparator，order 仅取 asc 或 desc，
     * 排序完全在 JVM 内完成，因此不存在 SQL 注入面；代价是需先把命中结果全量载入内存，数据量大时开销较高。
     * @param entries 待排序的原始条目列表，会被原地 sort
     * @param sort 字段白名单 name/modified/size/duration，非法值返回 400
     * @param order 方向白名单 asc/desc，非法值返回 400
     * @param page 页码，大于等于 0，越界返回空窗口
     * @param size 每页条数，范围 1 到 100
     * @param breadcrumbs 目录浏览用的面包屑，搜索时为 List.of()
     * @param writable 目录是否可写，来自 StorageService.canWrite
     * @param canSetScope 是否允许设置范围，取本机请求且非根目录
     * @param includePath 是否为每条媒体回填面包屑，搜索为 true、目录浏览为 false
     * @return 含当前页、过滤前总数与三个标志的 CatalogPage
     */
    private CatalogPage page(List<Entry> entries, String sort, String order, int page, int size,
                             List<FolderIndex.Crumb> breadcrumbs, boolean writable, boolean canSetScope,
                             boolean includePath) {
        // 入口统一校验：page 不能为负、size 限定 1 到 100 以防一次性拉全表，order 只接受 asc 或 desc。
        // sort 不在此处校验，而由下方 switch 的白名单兜底，非法值同样落到 400，避免两处维护同一份白名单。
        if (page < 0 || size < 1 || size > 100 || !List.of("asc", "desc").contains(order)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页或排序参数无效。");
        }
        // 名称排序交给 MediaNames.order()（中文与数字自然序），而非 String 默认字典序，保证「第2集」排在「第10集」之前。
        Comparator<Entry> names = Comparator.comparing(Entry::title, MediaNames.order());
        boolean descending = order.equals("desc");
        // 排序字段白名单：每个 case 只选择一个已构造好的 Comparator，sort 字符串本身从不进入 SQL，
        // 因此即便传入恶意片段也没有注入风险；这是「内存排序」相对「拼接 SQL 排序子句」的核心取舍。
        Comparator<Entry> compare = switch (sort) {
            case "name" -> descending ? names.reversed() : names;
            case "modified" -> numericOrder(Entry::modifiedAt, descending);
            case "size" -> numericOrder(Entry::sizeBytes, descending);
            case "duration" -> numericOrder(Entry::durationSeconds, descending);
            // 白名单兜底：未登记的 sort 一律返回 400，防止任意字段或表达式被当作排序键。
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "不支持所选排序方式。");
        };
        // 多级比较：先按 isMedia 把目录（false）排在媒体（true）之前；两个目录且按 size 或 duration 排序时返回 0（目录无此字段、保持原序）；
        // 最后以名称、id 兜底，保证结果稳定且同键值时顺序可预测。
        entries.sort(Comparator.comparing(Entry::isMedia)
                .thenComparing((first, second) -> !first.isMedia() && !second.isMedia()
                        && (sort.equals("size") || sort.equals("duration")) ? 0 : compare.compare(first, second))
                .thenComparing(names).thenComparing(Entry::id));
        // 用 long 计算 page 乘 size 防止 int 溢出；再与 entries.size() 取小，使 page 越界时 start 落在末尾、窗口为空而非报错。
        int start = (int) Math.min((long) page * size, entries.size());
        // subList 只取 [start, start 加 size) 窗口；stream 中按 includePath 决定是否为媒体回填面包屑，其余条目 path 置空。
        List<Entry> window = entries.subList(start, Math.min(start + size, entries.size())).stream()
                .map(item -> item.withPath(includePath && item.isMedia()
                        ? folders.findPath(item.path().getFirst().name()).map(folders::breadcrumbs).orElse(List.of())
                        : List.of())).toList();
        // total 用过滤与分页前的 entries.size()，供前端计算总页数；三个标志原样透传给响应。
        return new CatalogPage(window, entries.size(), page, size, breadcrumbs, writable, canSetScope);
    }

    /**
     * 构造数值型字段的比较器，供 modified、size、duration 复用。
     * @param value 取数函数，从 Entry 提取可比较字段
     * @param descending 是否倒序
     * @param <T> 字段类型，需实现 Comparable
     * @return null 安全的 Comparator，null（目录或元数据缺失）一律排到末尾
     */
    private static <T extends Comparable<? super T>> Comparator<Entry> numericOrder(
            java.util.function.Function<Entry, T> value, boolean descending) {
        Comparator<T> numbers = descending ? Comparator.reverseOrder() : Comparator.naturalOrder();
        // nullsLast 保证文件夹（size、duration 为 null）与元数据缺失的媒体不会因拆箱异常中断排序，且统一沉到末尾。
        return Comparator.comparing(value, Comparator.nullsLast(numbers));
    }

    /**
     * 列表中的单个条目，目录与媒体共用同一结构。
     * 字段含义与单位：id 为目录或媒体唯一标识；kind 为 folder 或由 LibraryFiles 推导的媒体类型；format 为扩展名；
     * modifiedAt 为毫秒时间戳；sizeBytes 为字节数（目录为 null）；durationSeconds 单位为秒（目录或缺失为 null）；
     * width、height 单位为像素；favorite 是否收藏；positionMs 为上次观看位置（毫秒）；watched 是否看完；path 为面包屑（目录为空）。
     */
    record Entry(String id, String title, String kind, String format, long modifiedAt, Long sizeBytes,
                 Double durationSeconds, Integer width, Integer height, boolean favorite, Long positionMs,
                 boolean watched, List<FolderIndex.Crumb> path) {

        /** 目录以 kind 等于 folder 标识，其余均为媒体；排序据此把目录置顶。 */
        boolean isMedia() {
            return !kind.equals("folder");
        }

        /** 以不可变方式重建 Entry，仅替换 path，用于搜索结果回填面包屑而不改动其它字段。 */
        Entry withPath(List<FolderIndex.Crumb> breadcrumbs) {
            return new Entry(id,title,kind,format,modifiedAt,sizeBytes,durationSeconds,width,height,
                    favorite,positionMs,watched,breadcrumbs);
        }
    }

    /**
     * 分页响应体：items 为当前页条目；total 为过滤与分页前总数；page、size 为当前分页参数；
     * breadcrumbs 为目录浏览的层级路径；writable 表示目录是否可写；canSetScope 表示是否允许设置范围。
     */
    record CatalogPage(List<Entry> items, int total, int page, int size, List<FolderIndex.Crumb> breadcrumbs,
                       boolean writable, boolean canSetScope) {
    }
}
