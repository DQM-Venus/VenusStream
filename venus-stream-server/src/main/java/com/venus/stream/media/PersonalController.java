package com.venus.stream.media;

import java.security.Principal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 个人中心 REST 控制器：聚合收藏、继续观看、播放历史、单媒体状态，以及播放会话的创建与进度上报。
 * 架构位置：处于「Web/安卓 HTTP 接口 → media_favorite、media_progress、playback_history 三张表」的写边界；
 * 协作类：JdbcTemplate 执行 SQL，TransactionTemplate 把「写历史 加 写进度」包成原子事务，MediaIndex 校验媒体存在，
 * AppSecurity 由 Principal 判定来源（web 或 android 及设备 id），LibraryFiles 提供格式白名单与类型推导。
 * 关键设计：本库为单人私人媒体库，收藏与进度按 media_id 全局唯一、不带 user_id，网页与安卓天然共享同一份状态；
 * 因此越权防护不依赖用户维度，而依赖播放会话：每次播放发一个不可猜的 sessionId 绑定 media_progress，
 * 进度上报的 UPDATE 以「id 加 source 加 device_id 加 event_seq」限定归属与顺序，event_seq 单调递增实现幂等与防乱序。
 * 多写操作一律放进事务，避免历史与进度落库不一致；manual 手动标记会把 session_id 置空，使进行中的自动上报失效，保证手动优先。
 */
@RestController
@RequestMapping("/api/me")
class PersonalController {

    /** 执行收藏、进度、历史 SQL 的 JDBC 模板。 */
    private final JdbcTemplate jdbc;
    /** 事务模板：把一次请求内的多条写（如 begin 的历史与进度、tick 的历史与进度）包成原子操作。 */
    private final TransactionTemplate transactions;
    /** 媒体索引：requireMedia 据此确认 id 对应媒体确实存在，避免为不存在的媒体写入状态。 */
    private final MediaIndex media;
    private final FavoriteArchives favoriteArchives;

    /**
     * 构造器由 Spring 调用；控制器无可变请求态，可并发处理多设备请求。
     * 由于状态表按 media_id 全局唯一，并发写入的正确性依赖事务与 event_seq 条件，而非本地锁。
     * @param jdbc JDBC 模板
     * @param transactions 事务模板
     * @param media 媒体索引，用于校验 id 存在性
     * @param favoriteArchives 收藏压缩包的分类缓存
     */
    PersonalController(JdbcTemplate jdbc, TransactionTemplate transactions, MediaIndex media, FavoriteArchives favoriteArchives) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.media = media;
        this.favoriteArchives = favoriteArchives;
    }

    /**
     * 查询单个媒体的收藏与最新进度状态。
     * HTTP：GET /api/me/media/{id}，成功 200，响应体 MediaState；媒体不存在时 404。
     * 鉴权由全局安全链执行。进度按媒体 ID 存储，同一账户下的网页和设备共享。
     * 幂等性：纯读，重复调用结果一致。
     * 边界：无进度行时返回 position 为 0、duration 为 null、watched 为 false、source 为 null 的默认值；收藏用 EXISTS 判定。
     * @param id 媒体唯一标识，经 requireMedia 校验存在
     * @return 收藏标志与 progress 的 position、watched、source 组成的状态；positionMs 与 durationMs 单位均为毫秒，后者可空
     */
    @GetMapping("/media/{id}")
    MediaState state(@PathVariable String id) {
        requireMedia(id);
        // 用 EXISTS 子查询判定是否收藏，Boolean.TRUE.equals 兼容驱动返回 null 的情况，避免空指针拆箱。
        boolean favorite = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM media_favorite WHERE media_id=?)", Boolean.class, id));
        // 进度表按 media_id 单行语义；取第一条即为该媒体的最新状态，无需再按时间筛选。
        return jdbc.query("SELECT position_ms,duration_ms,watched,source FROM media_progress WHERE media_id=?",
                        (row, n) -> new MediaState(favorite, row.getLong(1), number(row, "duration_ms"),
                                row.getBoolean(3), row.getString(4)), id)
                // 无进度记录时仍回传收藏状态，仅把位置、时长、看完与来源置默认，避免前端因缺数据而误判。
                .stream().findFirst().orElse(new MediaState(favorite, 0, null, false, null));
    }

    /**
     * 收藏指定媒体。
     * HTTP：PUT /api/me/favorites/{id}，成功 204（无响应体）；媒体不存在时 404。
     * 鉴权由全局安全链执行。收藏按媒体 ID 在单账户媒体库内共享。
     * 幂等性：INSERT OR IGNORE 使重复收藏不报错、不产生重复行，可安全重试。
     * @param id 媒体唯一标识，经 requireMedia 校验存在
     * @return 204 空响应
     */
    @PutMapping("/favorites/{id}")
    ResponseEntity<Void> favorite(@PathVariable String id) {
        requireMedia(id);
        // OR IGNORE 依赖 media_id 唯一约束实现幂等；created_at 用 now() 记录收藏时间，供收藏视图按时间排序。
        jdbc.update("INSERT OR IGNORE INTO media_favorite (media_id,created_at) VALUES (?,?)", id, now());
        return ResponseEntity.noContent().build();
    }

    /**
     * 取消收藏指定媒体。
     * HTTP：DELETE /api/me/favorites/{id}，成功 204（无响应体）。
     * 由全局安全链校验网页会话或设备身份。
     * 幂等性：DELETE 不存在的行也无副作用，重复调用恒返回 204；此处刻意不调用 requireMedia，与 favorite 的 404 行为不同。
     * @param id 媒体唯一标识，不校验存在性
     * @return 204 空响应
     */
    @DeleteMapping("/favorites/{id}")
    ResponseEntity<Void> unfavorite(@PathVariable String id) {
        jdbc.update("DELETE FROM media_favorite WHERE media_id=?", id);
        return ResponseEntity.noContent().build();
    }

    /**
     * 开启一次播放会话，返回后续进度上报要携带的 sessionId。
     * HTTP：POST /api/me/media/{id}/playback，成功 200，响应体 Playback（含 sessionId）；媒体不存在时 404。
     * 鉴权：Principal 可为空（网页来源）；有设备主体时视为安卓。来源只影响 source 与 device_id 记录，不限制访问。
     * 幂等性：非幂等，每次调用都新建一条 playback_history 与一个新 sessionId。
     * 事务：插入历史行与 upsert 进度行放在同一事务，避免两者不一致。
     * @param id 媒体唯一标识，经 requireMedia 校验存在
     * @param principal 认证主体，用于区分 web 与 android 并取 device_id
     * @return 携带新会话 id 的 Playback；sessionId 为随机 UUID，作为进度上报的凭据
     */
    @PostMapping("/media/{id}/playback")
    Playback begin(@PathVariable String id, Principal principal) {
        requireMedia(id);
        // 来源区分：有设备主体（Principal）即安卓、记 android 并带 device_id；无则网页、记 web 且 device_id 为空。
        // 每次播放生成不可猜的随机会话 id：既是 playback_history 主键，也是 media_progress 绑定的会话键，
        // 使后续进度上报只能作用于本次会话，构成防越权的第一道边界；time 为毫秒时间戳，统一记录创建与更新时刻。
        var device = AppSecurity.device(principal);
        String source = device == null ? "web" : "android";
        String sessionId = UUID.randomUUID().toString();
        long time = now();
        transactions.executeWithoutResult(tx -> {
            // 事务内第一条：以 sessionId 为主键写入播放历史，记录开始与更新时刻、来源及设备；
            // event_seq 初始值为 -1，既允许首个合法序号 0，也能区分尚无上报的会话。
            jdbc.update("""
                    INSERT INTO playback_history (id,media_id,started_at,updated_at,source,device_id)
                    VALUES (?,?,?,?,?,?)
                    """, sessionId, id, time, time, source, device == null ? null : device.id());
            // 事务内第二条：upsert 进度行。ON CONFLICT(media_id) 时仅把 session_id 换成新会话，
            // 不重置 position、watched、updated_at，从而「从上次进度继续播放」而非清零，同时让旧会话的上报失效。
            jdbc.update("""
                    INSERT INTO media_progress (media_id,position_ms,watched,updated_at,source,session_id)
                    VALUES (?,0,0,?,?,?)
                    ON CONFLICT(media_id) DO UPDATE SET session_id=excluded.session_id
                    """, id, time, source, sessionId);
        });
        // 把新会话 id 交还客户端；此后每次 tick 都必须携带它，服务端据此定位并校验归属。
        return new Playback(sessionId);
    }

    /**
     * 上报一次播放进度（心跳），按 event_seq 保证幂等与有序。
     * HTTP：PUT /api/me/playback/{sessionId}，成功 204（无响应体）；位置或 seq 非法时 400。
     * 鉴权：Principal 可为空（网页）；来源必须与创建会话时一致，否则 WHERE 条件不匹配、更新被静默忽略。
     * 幂等性：由 event_seq 单调递增保证——重复或乱序（序号不大于当前值）的上报不会命中 UPDATE，也不会覆盖进度。
     * 事务：更新历史行与同步进度行放在同一事务，仅当历史行确实被更新（applied 为 1）才写进度。
     * @param sessionId begin 返回的播放会话 id，作为 playback_history 主键
     * @param event 上报体：seq 为单调递增序号（须大于等于 0）、positionMs 与 durationMs 单位毫秒、ended 表示是否看完
     * @param principal 认证主体，用于重算 source 与 device_id 做归属校验
     * @return 204 空响应；无匹配会话或过期序号时也返回 204，不报错
     */
    @PutMapping("/playback/{sessionId}")
    ResponseEntity<Void> tick(@PathVariable String sessionId, @RequestBody Tick event, Principal principal) {
        var device = AppSecurity.device(principal);
        String source = device == null ? "web" : "android";
        // 位置合法性校验：以客户端上报的 durationMs 为上界；注意该时长未与媒体元数据核对，属信任边界。
        long position = checkedPosition(event.positionMs(), event.durationMs());
        // seq 只校验非负；真正的「单调递增、幂等、防乱序」由下方 UPDATE 的 event_seq 小于新 seq 条件落实。
        if (event.seq() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "观看进度序号无效。");
        }
        long time = now();
        transactions.executeWithoutResult(tx -> {
            // WHERE 四个条件共同防越权与乱序：id 锁定本次会话行；source 与 device_id 要求上报来源与建会话时一致，
            // 网页来源无法冒写安卓记录（device_id 用 IS 而非等号，才能与 NULL 正确匹配）；event_seq 小于新 seq 只接受递增序号，
            // 重复包与迟到包因此匹配不到行，实现单调递增幂等与有序，且不会用旧数据覆盖较新的进度。
            int applied = jdbc.update("""
                    UPDATE playback_history SET position_ms=?,duration_ms=?,watched=?,updated_at=?,event_seq=?
                    WHERE id=? AND source=? AND device_id IS ? AND event_seq<?
                    """, position, event.durationMs(), event.ended(), time, event.seq(), sessionId,
                    source, device == null ? null : device.id(), event.seq());
            // 仅当历史行确实被更新（序号有效、归属匹配）才同步 media_progress，避免过期或重复事件覆盖当前进度；
            // 进度侧再以 session_id 相等限定，确保只有持有当前会话的上报能改写进度。
            if (applied == 1) {
                jdbc.update("""
                        UPDATE media_progress SET position_ms=?,duration_ms=?,watched=?,updated_at=?,source=?
                        WHERE session_id=?
                        """, position, event.durationMs(), event.ended(), time, source, sessionId);
            }
        });
        return ResponseEntity.noContent().build();
    }

    /**
     * 手动标记进度（拖动进度条或标记已看、未看），优先级高于进行中的自动上报。
     * HTTP：PUT /api/me/media/{id}/progress，成功 204（无响应体）；媒体不存在时 404，位置非法时 400。
     * 全局安全链校验网页会话，手动记录按媒体 ID 写入单账户媒体库。
     * 幂等性：以 media_id 做 upsert，重复调用以最后一次为准；同时把 session_id 置空，使旧会话的 tick 无法再覆盖手动值。
     * 事务：upsert 进度与按需补写一条历史放在同一事务。
     * @param id 媒体唯一标识，经 requireMedia 校验存在
     * @param entry 手动体：positionMs 为待设位置（毫秒），watched 为是否标记看完
     * @return 204 空响应
     */
    @PutMapping("/media/{id}/progress")
    ResponseEntity<Void> manual(@PathVariable String id, @RequestBody Manual entry) {
        // 取媒体实体以拿到元数据里的时长，用于把手动位置校验并截断到片长范围。
        MediaItem item = requireMedia(id);
        Double duration = item.metadata() == null ? null : item.metadata().durationSeconds();
        // 元数据时长单位为秒，乘 1000 转为毫秒；缺失时为 null，后续 checkedPosition 将跳过时长上界校验。
        Long durationMs = duration == null ? null : Math.round(duration * 1000);
        // 以元数据时长（而非客户端自报）为上界做校验与截断，避免手动写入超出片长的位置。
        long position = checkedPosition(entry.positionMs(), durationMs);
        long time = now();
        transactions.executeWithoutResult(tx -> {
            // upsert 进度并标记来源为 manual：ON CONFLICT 时无条件覆盖位置、时长、看完状态与时间，体现手动优先；
            // session_id 置为 NULL 使任何进行中会话的 tick 因 session_id 相等条件不成立而失效，不会再回写自动进度。
            jdbc.update("""
                    INSERT INTO media_progress (media_id,position_ms,duration_ms,watched,updated_at,source,session_id)
                    VALUES (?,?,?,?,?,'manual',NULL)
                    ON CONFLICT(media_id) DO UPDATE SET position_ms=excluded.position_ms,
                        duration_ms=excluded.duration_ms,watched=excluded.watched,updated_at=excluded.updated_at,
                        source='manual',session_id=NULL
                    """, id, position, durationMs, entry.watched(), time);
            // 仅当确有进度或标记看完才补一条播放历史，避免 0 进度的空操作污染历史视图；
            // 该行 source 为 manual、event_seq 为 0，会被历史视图的 event_seq 大于等于 0 条件纳入。
            if (position > 0 || entry.watched()) {
                jdbc.update("""
                        INSERT INTO playback_history (id,media_id,position_ms,duration_ms,watched,
                            started_at,updated_at,source,event_seq)
                        VALUES (?,?,?,?,?,?,?,'manual',0)
                        """, UUID.randomUUID().toString(), id, position, durationMs, entry.watched(), time, time);
            }
        });
        return ResponseEntity.noContent().build();
    }

    /**
     * 统一的个人列表视图：收藏、继续观看、播放历史三选一，按最近活动时间倒序分页。
     * HTTP：GET /api/me/{view}，view 由路径正则限定为 favorites、continue 或 history，成功 200，响应体 Shelf；分页非法时 400，view 越界 404。
     * 全局安全链校验网页会话或设备身份，三个视图读取同一账户下的共享记录。
     * 幂等性：纯读，重复调用一致；COUNT 与分页查询放在同一只读事务，保证 total 与 items 取自同一快照。
     * 三视图差异：收藏按收藏时间列出（含可能失效的媒体）、继续观看仅列未看完且有进度且可用的媒体、历史按每次播放会话列出（同一媒体可多行）。
     * @param view 视图名，路径正则已限定取值
     * @param page 页码从 0 起，必须大于等于 0
     * @param size 每页条数，范围 1 到 100，默认 24
     * @param includeReadable 仅对 favorites 生效：为 true 时放宽到所有可读格式，其余情况一律只保留音视频
     * @param category 收藏专栏，支持 all、video、audio、comic、novel
     * @return 当前页历史条目与过滤后总数；条目含媒体信息与来源
     */
    @GetMapping("/{view:favorites|continue|history}")
    Shelf shelf(@PathVariable String view, @RequestParam(defaultValue = "0") int page,
                @RequestParam(defaultValue = "24") int size,
                @RequestParam(defaultValue = "false") boolean includeReadable,
                @RequestParam(defaultValue = "all") String category) {
        // 分页边界：page 不能为负、size 限定 1 到 100；view 的合法性已由路径正则与 switch 双重保证，无需在此再校验。
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数无效。");
        }
        boolean favorites = view.equals("favorites");
        if (!List.of("all", "video", "audio", "comic", "novel").contains(category) ||
                (!favorites && !category.equals("all"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "收藏专栏无效。");
        }
        // 三个视图各自生成一段以 media 为主体的 SELECT，并统一把「最近活动时间」别名为 activity_at 供外层排序；
        // 差异在于数据来源与过滤条件：收藏看 media_favorite 表、继续观看看 media_progress 表、历史看 playback_history 表。
        String selected = switch (view) {
            // 收藏视图：以 media_favorite 为驱动表 JOIN media，activity_at 取收藏时间 f.created_at，LEFT JOIN 进度补齐观看状态；
            // 不按 available、watched 过滤，因此已失效或已看完的媒体仍会保留在收藏列表里。
            case "favorites" -> """
                    SELECT m.id,m.id AS media_id,m.title,m.format,m.available,
                        COALESCE(p.position_ms,0) AS position_ms,p.duration_ms,COALESCE(p.watched,0) AS watched,
                        f.created_at AS activity_at,p.source,
                        CASE WHEN %s THEN 'video'
                             WHEN %s THEN 'audio'
                             WHEN m.format='cbz' OR c.comic=1 THEN 'comic'
                             WHEN m.format='txt' THEN 'novel'
                             ELSE 'other' END AS favorite_category
                    FROM media_favorite f JOIN media m ON m.id=f.media_id
                         LEFT JOIN media_progress p ON p.media_id=m.id
                    """.formatted(LibraryFiles.videoSql("m.format"), "m.format IN ('" +
                    String.join("','", LibraryFiles.audioExtensions()) + "')") + FavoriteArchives.JOIN;
            // 继续观看：仅取 watched 为 0、position_ms 大于 0 且 media 可用（available 为 1）的记录，activity_at 取进度更新时间；
            // 这三个条件共同排除「未开始」「已看完」「已失效」的媒体，聚焦真正需要续播的条目。
            case "continue" -> """
                    SELECT m.id,m.id AS media_id,m.title,m.format,m.available,
                        p.position_ms,p.duration_ms,p.watched,p.updated_at AS activity_at,p.source,NULL AS favorite_category
                    FROM media_progress p JOIN media m ON m.id=p.media_id
                    WHERE p.watched=0 AND p.position_ms>0 AND m.available=1
                    """;
            // 历史：以 playback_history 每行一次会话为单位 JOIN media，activity_at 取该行更新时间，event_seq 大于等于 0 才纳入；
            // 与另两视图不同，这里不按 media_id 去重，同一媒体多次播放会出现多行，完整反映每次观看。
            case "history" -> """
                    SELECT h.id,m.id AS media_id,m.title,m.format,m.available,
                        h.position_ms,h.duration_ms,h.watched,h.updated_at AS activity_at,h.source,NULL AS favorite_category
                    FROM playback_history h JOIN media m ON m.id=h.media_id WHERE h.event_seq>=0
                    """;
            // 兜底：路径正则已把 view 限定为三种取值，正常不会走到这里，保留以防映射被改动。
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该观看列表。");
        };
        // 保留旧客户端请求的筛选规则，专栏查询统一在分页前完成。
        boolean readableFavorites = favorites && (includeReadable || !category.equals("all"));
        String rows = "SELECT * FROM (" + selected + ")";
        if (!readableFavorites) rows += " WHERE " + LibraryFiles.audiovisualSql("format");
        boolean filteredCategory = !category.equals("all");
        if (filteredCategory) rows += " WHERE favorite_category=?";
        String filtered = rows;
        // 用只读事务包住 COUNT 与分页查询，避免两次读之间收藏或进度变动导致 total 与 items 对不上。
        Shelf shelf = transactions.execute(tx -> {
            // total 统计的是格式过滤之后、分页之前的行数，供前端计算总页数；用 long 承接避免大库溢出。
            Object[] categoryArgs = filteredCategory ? new Object[] {category} : new Object[0];
            long total = jdbc.queryForObject("SELECT COUNT(*) FROM (" + filtered + ")", Long.class, categoryArgs);
            // 统一按 activity_at 倒序、id 兜底稳定排序；LIMIT 与 OFFSET 下推到 SQL（区别于 CatalogController 的内存分页），
            // OFFSET 用 long 计算页码乘每页条数防止 int 溢出。
            long offset = (long) page * size;
            Object[] pageArgs = filteredCategory ? new Object[] {category, size, offset} : new Object[] {size, offset};
            List<HistoryItem> items = jdbc.query("SELECT * FROM (" + filtered + ") ORDER BY activity_at DESC, id LIMIT ? OFFSET ?",
                    (row, n) -> new HistoryItem(row.getString("id"), row.getString("media_id"), row.getString("title"),
                            row.getString("format"), row.getBoolean("available"), row.getLong("position_ms"),
                            number(row, "duration_ms"), row.getBoolean("watched"), row.getLong("activity_at"),
                            row.getString("source"), LibraryFiles.kind(row.getString("format")), row.getString("favorite_category")),
                    pageArgs);
            boolean pending = readableFavorites && (category.equals("all") || category.equals("comic"))
                    && favoriteArchives.hasPending();
            return new Shelf(items, total, page, size, pending);
        });
        if (shelf.classificationPending()) favoriteArchives.schedule();
        return shelf;
    }

    /**
     * 校验媒体存在并返回实体，是多个写端点的前置守卫。
     * @param id 媒体唯一标识
     * @return 对应的 MediaItem
     * @throws ResponseStatusException 媒体不存在时抛出 404，阻止为无效 id 写入收藏或进度
     */
    private MediaItem requireMedia(String id) {
        return media.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到影片。"));
    }

    /**
     * 校验观看位置并把其截断到片长之内。
     * @param position 待写入的观看位置，单位毫秒，必须大于等于 0
     * @param duration 片长，单位毫秒，为 null 时跳过上界校验
     * @return 截断后的位置；duration 非空时不超过片长，否则原样返回
     * @throws ResponseStatusException 位置为负、片长非正或位置超出片长超过 1000 毫秒时抛出 400
     */
    private static long checkedPosition(long position, Long duration) {
        // 负位置、非正片长、以及超出片长 1 秒以上都视为非法；额外 1000 毫秒容差用来容忍播放器尾帧上报的轻微越界。
        if (position < 0 || (duration != null && (duration <= 0 || position > duration + 1000))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "观看位置超出影片时长。");
        }
        // 最终把位置截断到片长，保证落库值不越界；duration 缺失时无上界可依，原样返回。
        return duration == null ? position : Math.min(position, duration);
    }

    /** 返回当前系统时间戳，单位毫秒，统一所有 created_at 与 updated_at 的时间基准。 */
    private static long now() {
        return System.currentTimeMillis();
    }

    /** null 安全地取 long 列：duration_ms 等可为 NULL 的列经 getObject 取数后再转换，避免直接拆箱导致空指针。 */
    private static Long number(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.longValue();
    }

    /**
     * 单媒体状态响应：favorite 是否收藏；positionMs 观看位置（毫秒）；durationMs 片长（毫秒，可空）；
     * watched 是否看完；source 最近进度来源（web、android 或 manual，无进度时为 null）。
     */
    record MediaState(boolean favorite, long positionMs, Long durationMs, boolean watched, String source) {
    }

    /** 开启会话的响应：id 即后续 tick 必须携带的 sessionId（随机 UUID）。 */
    record Playback(String id) {
    }

    /**
     * 进度上报体：seq 为客户端单调递增的事件序号（须大于等于 0，用于幂等与防乱序）；
     * positionMs 当前位置（毫秒）；durationMs 客户端上报片长（毫秒，可空）；ended 是否播放结束（看完）。
     */
    record Tick(long seq, long positionMs, Long durationMs, boolean ended) {
    }

    /** 手动标记体：positionMs 待设位置（毫秒）；watched 是否标记看完。 */
    record Manual(long positionMs, boolean watched) {
    }

    /** 列表视图响应：items 当前页条目；total 过滤后总数；page 页码；size 每页条数。 */
    record Shelf(List<HistoryItem> items, long total, int page, int size, boolean classificationPending) {
    }

    /**
     * 列表条目：id 在收藏视图为媒体 id、历史视图为会话 id；mediaId 媒体唯一标识；title 标题；format 扩展名；
     * available 媒体当前是否可用；positionMs 观看位置（毫秒）；durationMs 片长（毫秒，可空）；watched 是否看完；
     * activityAt 最近活动时间（毫秒时间戳，用于排序）；source 来源（web、android 或 manual）；kind 由格式推导的媒体类型。
     */
    record HistoryItem(String id, String mediaId, String title, String format, boolean available, long positionMs,
                       Long durationMs, boolean watched, long activityAt, String source, String kind, String favoriteCategory) {
    }
}
