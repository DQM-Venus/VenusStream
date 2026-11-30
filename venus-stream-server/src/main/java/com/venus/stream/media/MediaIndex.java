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

/**
 * 媒体索引仓储：以 SQLite 保存媒体条目，并提供检索、探测结果写入、缺失标记与文件身份重关联。
 * 处于数据访问层，被 LibraryScan（扫描写入）、各 Controller（查询）与
 * LibraryMaintenanceController（重关联）调用；路径合法性由 LibraryFiles 负责，探测由 MediaProbe 完成。
 * 事务边界刻意做小：搜索用只读事务包住 count 与分页两条语句以保证快照一致，
 * identify 与 relink 用 executeWithoutResult 把「查询 + 多行更新」包进单个短事务，
 * 避免长期持锁，也保证重关联时收藏/进度迁移与索引改写要么全成要么全滚回。
 * 之所以大量依赖 last_seen_scan 与 available 两列，是为了让扫描只标记未在本轮出现者为缺失，
 * 而非物理删除，从而保留收藏与进度所引用的媒体编号供文件身份重关联复用。
 */
@Repository
class MediaIndex {

    /** JdbcTemplate，执行全部媒体表 SQL。 */
    private final JdbcTemplate jdbc;
    /** 短事务模板，用于需要多语句原子性的搜索、identify 与 relink。 */
    private final TransactionTemplate transactions;
    /** Jackson ObjectMapper，负责 metadata_json 与 MediaMetadata 的序列化/反序列化。 */
    private final ObjectMapper json;

    /**
     * 由 SQLiteDataSource 构造 JdbcTemplate 与事务管理器。
     * @param source SQLite 数据源
     * @param json 用于元数据 JSON 读写的 ObjectMapper
     */
    MediaIndex(SQLiteDataSource source, ObjectMapper json) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(new JdbcTransactionManager(source));
        this.json = json;
    }

    /**
     * 按标题模糊检索可用媒体并分页，仅返回音视频格式。
     * count 与分页查询放在同一只读事务内，保证 total 与 items 来自一致快照。
     * @param query 标题子串，大小写不敏感（instr + lower）
     * @param page 从 0 开始的页码，用于计算 OFFSET
     * @param size 每页条数
     * @return 含当前页条目与总数的 MediaPage
     */
    MediaPage search(String query, int page, int size) {
        return transactions.execute(status -> {
        // 过滤条件：available=1 表示仍在库内；instr(lower(...)) 实现大小写不敏感子串匹配；
        // audiovisualSql 把内部枚举出的音视频扩展名拼成 format IN (...) 条件。
            String filter = " FROM media WHERE available = 1 AND instr(lower(title), lower(?)) > 0 AND "
                    + LibraryFiles.audiovisualSql("format");
            long total = jdbc.queryForObject("SELECT COUNT(*)" + filter, Long.class, query);
        // 标题不区分大小写排序、id 兜底保证分页稳定；OFFSET 由 page*size 计算。
            List<MediaItem> items = jdbc.query("SELECT *" + filter
                    + " ORDER BY title COLLATE NOCASE, id LIMIT ? OFFSET ?", this::readItem,
                    query, size, (long) page * size);
            return new MediaPage(items, total, page, size);
        });
    }

    /**
     * 按媒体编号查找单条可用条目。
     * @param id 媒体编号
     * @return 命中则返回 MediaItem，缺失或不存在返回空
     */
    Optional<MediaItem> find(String id) {
        return jdbc.query("SELECT * FROM media WHERE id = ? AND available = 1", this::readItem, id)
                .stream().findFirst();
    }

    /**
     * 查询某可用媒体条目当前对应的相对路径。
     * @param id 媒体编号
     * @return 相对路径，条目缺失或不存在时返回空
     */
    Optional<String> findPath(String id) {
        return jdbc.queryForList("SELECT relative_path FROM media WHERE id = ? AND available = 1", String.class, id)
                .stream().findFirst();
    }

    /**
     * 列出指定父目录下的音频条目（inFolder 音频分支的快捷入口）。
     * @param parent 父目录相对路径
     * @return 按自然排序后的音频引用列表
     */
    List<AudioReference> audioIn(String parent) {
        return inFolder(parent, true);
    }

    /**
     * 列出指定父目录下的媒体条目，按中文自然排序返回。
     * audio=false 走视频分支（videoSql 拼 IN 条件）；audio=true 走音频分支，
     * 用随扩展名个数动态生成的 ? 占位符绑定参数，避免把用户输入拼进 SQL。
     * @param parent 父目录相对路径
     * @param audio true 查音频，false 查视频
     * @return 条目列表，排序为标题自然序再按 id 兜底
     */
    List<AudioReference> inFolder(String parent, boolean audio) {
        // 中文自然排序比较器：数字按数值、中文按拼音，见 MediaNames。
        var names = MediaNames.order();
        if (!audio) return jdbc.query("SELECT id, title FROM media WHERE parent_path=? AND available=1 AND "
                + LibraryFiles.videoSql("format"), (row, n) -> new AudioReference(row.getString("id"), row.getString("title")),
                parent).stream().sorted(Comparator.comparing(AudioReference::title, names).thenComparing(AudioReference::id)).toList();
        var formats = LibraryFiles.audioExtensions();
        var parameters = new ArrayList<String>(formats.size() + 1);
        parameters.add(parent);
        parameters.addAll(formats);
        // 占位符数量等于音频扩展名个数，全部通过参数绑定；扩展名来自内部枚举而非用户输入。
        String placeholders = String.join(",", Collections.nCopies(formats.size(), "?"));
        return jdbc.query("""
                SELECT id, title FROM media
                WHERE parent_path = ? AND available = 1 AND format IN (%s)
                """.formatted(placeholders), (row, number) -> new AudioReference(row.getString("id"), row.getString("title")),
                parameters.toArray()).stream()
                .sorted(Comparator.comparing(AudioReference::title, names).thenComparing(AudioReference::id))
                .toList();
    }

    /**
     * 判断某相对路径是否已有可复用的探测结果。
     * 命中条件：相对路径、大小、修改时间三项完全一致且 probe_status='ready'；此外还要满足
     * 该格式无需 FFprobe（图片/压缩包/文本）或 metadata_json 的 probeRevision 等于当前修订号，
     * 以保证探测逻辑升级后旧缓存会失效并被重新探测。
     * @param relative 相对路径
     * @param size 文件大小（字节）
     * @param modifiedAt 修改时间（毫秒）
     * @return true 表示可直接复用、无需重新探测
     */
    boolean hasCurrentMetadata(String relative, long size, long modifiedAt) {
        // 用 EXISTS 只取一个布尔值；(? OR json_extract(...)=?) 中前项是可直接读取的格式，
        // 后项是探测修订号，二者任一成立即认为元数据仍新鲜。
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM media
                WHERE relative_path = ? AND size_bytes = ? AND modified_at = ? AND probe_status = 'ready'
                    AND (? OR json_extract(metadata_json, '$.probeRevision') = ?))
                """, Boolean.class, relative, size, modifiedAt, LibraryFiles.readable(LibraryFiles.extension(Path.of(relative))),
                MediaMetadata.PROBE_REVISION));
    }

    /**
     * 标记某条媒体在本轮扫描中已出现（刷新 last_seen_scan 并恢复 available=1）。
     * @param relative 相对路径
     * @param scanId 本轮扫描 id
     */
    void markSeen(String relative, String scanId) {
        jdbc.update("UPDATE media SET last_seen_scan = ?, available = 1 WHERE relative_path = ?", scanId, relative);
    }

    /**
     * 依据 Windows 文件身份处理改名/移动：把旧索引条目的路径字段重定位到当前路径，并维护 file_identity。
     * identity 为 null（非 Windows 或读取失败）时清空该路径的身份列，避免残留导致误匹配。
     * 仅当「当前路径尚无条目」且「文件身份恰好唯一匹配一条旧记录」且目标确由旧路径移动而来
     * 时才改写相对路径；多义匹配（size!=1）保持原状，防止把收藏/进度错挂到别的文件。
     * 整段放在一个短事务内，保证查询与更新之间不被其他扫描插入。
     * @param root 媒体根目录，用于验证旧路径确已不存在/已移动
     * @param relative 当前相对路径
     * @param identity 文件身份字符串，可为 null
     */
    void identify(Path root, String relative, String identity) {
        // 拿不到文件身份时清空该路径已有身份，避免下次扫描用陈旧身份误关联。
        if (identity == null) {
            jdbc.update("UPDATE media SET file_identity=NULL WHERE relative_path=? AND file_identity IS NOT NULL", relative);
            return;
        }
        transactions.executeWithoutResult(status -> {
        // 当前路径已有条目则无需重定位（属于正常覆盖写），只需在末尾更新身份列。
            var atPath = jdbc.queryForList("SELECT id FROM media WHERE relative_path=?", String.class, relative);
            if (atPath.isEmpty()) {
        // 按文件身份反查旧记录；恰好一条才安全，多条说明身份冲突，不做改写。
                var matches = jdbc.queryForList("SELECT relative_path FROM media WHERE file_identity=?", String.class, identity);
        // 唯一匹配且旧路径确已不在原处（movedFrom）才认定为同卷改名/移动，
        // 随后把 title/parent_path/format 等路径相关字段一并改到新路径。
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
        // 用 IS NOT ?（SQLite 的空安全比较）仅在身份确有变化时更新，减少无谓写。
            jdbc.update("UPDATE media SET file_identity=? WHERE relative_path=? AND file_identity IS NOT ?",
                    identity, relative, identity);
        });
    }

    /**
     * 校验「旧路径 → 目标路径」是否为同一次改名/移动。
     * 旧文件已不存在（NoSuchFileException）视为已移动返回 true；旧路径仍在且真实路径
     * 与目标一致但字符串不同也返回 true；其余 IO 异常保守返回 false。
     * @return true 表示可安全把旧条目重定位到目标路径
     */
    private static boolean movedFrom(Path root, String previous, String destination) {
        try {
        // toRealPath 解析旧路径；若文件已被移走会抛 NoSuchFileException。
            Path old = root.resolve(previous).toRealPath();
            return root.relativize(old).toString().equals(destination) && !previous.equals(destination);
        // 旧路径已消失：正是改名/移动后的预期状态，允许重定位。
        } catch (NoSuchFileException exception) {
            return true;
        // 其他 IO 异常无法确认，保守放弃重定位，避免错挂收藏与进度。
        } catch (IOException exception) {
            return false;
        }
    }

    /**
     * 保存/更新媒体条目的便捷重载，文件身份列写 null。
     * 参数含义与六参重载一致，最终委托给带 identity 的版本。
     */
    void save(String relative, long size, long modifiedAt, MediaMetadata metadata, String scanId) {
        save(relative, size, modifiedAt, metadata, scanId, null);
    }

    /**
     * 以相对路径为冲突键 upsert 媒体条目，写入标题、格式、大小、修改时间、探测状态与元数据 JSON。
     * 标题取文件名去扩展名；探测失败且格式需要 FFprobe 时 probe_status 记为 failed，否则 ready。
     * available 恒置 1，last_seen_scan 记本轮 id，使本轮出现过的条目不会被标记缺失。
     * @param relative 相对根目录路径（唯一键）
     * @param size 文件大小（字节）
     * @param modifiedAt 修改时间（毫秒）
     * @param metadata 探测元数据，可为 null
     * @param scanId 本轮扫描或来源标记（如 uploaded）
     * @param identity Windows 文件身份，可为 null
     */
    void save(String relative, long size, long modifiedAt, MediaMetadata metadata, String scanId, String identity) {
        Path path = Path.of(relative);
        String name = path.getFileName().toString();
        int extension = name.lastIndexOf('.');
        String title = extension > 0 ? name.substring(0, extension) : name;
        String format = LibraryFiles.extension(path);
        // metadata 为 null 时写 SQL NULL，避免序列化出字面量 null。
        String details = metadata == null ? null : json.writeValueAsString(metadata);
        // ON CONFLICT(relative_path) 做 upsert：同路径重扫覆盖字段，不新增重复行。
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

    /**
     * 整库标记缺失：把所有「本轮未出现且仍可用」的条目置 available=0。
     * 仅在完整扫描成功后调用，避免把尚未遍历的文件误判为丢失；保留行本身以便日后重关联。
     * @param scanId 本轮扫描 id
     * @return 被标记为缺失的行数
     */
    int markMissing(String scanId) {
        return jdbc.update("UPDATE media SET available = 0 WHERE last_seen_scan <> ? AND available = 1", scanId);
    }

    /**
     * 局部标记缺失：仅针对给定路径及其子树（前缀匹配）把本轮未出现的可用条目置 available=0。
     * 用 File.separator 拼前缀，配合 relative_path=? 精确匹配目录本身与 substr 前缀匹配后代。
     * @param path 变更目录的相对路径
     * @param scanId 本轮扫描 id
     */
    void markMissingUnder(String path, String scanId) {
        // 前缀带分隔符，避免把同名前缀的其他目录（如 foo 与 foobar）误纳入。
        String prefix = path + File.separator;
        jdbc.update("""
                UPDATE media SET available=0 WHERE available=1 AND last_seen_scan<>?
                AND (relative_path=? OR substr(relative_path,1,length(?))=?)
                """, scanId, path, prefix, prefix);
    }

    /**
     * 查询可用于重关联的候选条目，供维护界面选择缺失项或目标项。
     * available=true 查在库目标、false 查缺失项；按路径子串过滤，最多返回 100 条。
     * @param available true 查可用条目，false 查缺失条目
     * @param query 相对路径子串，大小写不敏感
     * @return 候选列表（id、标题、路径、类型）
     */
    List<RelinkEntry> relinkOptions(boolean available, String query) {
        return jdbc.query("""
                SELECT id,title,relative_path,format FROM media WHERE available=? AND instr(lower(relative_path),lower(?))>0
                ORDER BY title COLLATE NOCASE, id LIMIT 100
                """, (row, number) -> new RelinkEntry(row.getString(1), row.getString(2), row.getString(3),
                LibraryFiles.kind(row.getString(4))), available ? 1 : 0, query);
    }

    /**
     * 把一条缺失媒体（旧）关联到一条仍在库内的同类文件（新），迁移其收藏与播放进度。
     * 目标校验十分严格：两 id 非空且不同、旧条目必须 available=0、新条目必须 available=1、
     * 两者类型（kind）一致、旧路径在磁盘上确已不存在、新路径仍能定位到真实文件；
     * 任一不满足抛 409 Conflict，避免把进度错挂到不相关文件。
     * 全部迁移（收藏、进度、播放历史、阅读进度、票据清理、索引字段复制）在一个事务内完成，
     * 先给新 id 让出相对路径再复制字段，最后删除新 id，始终保留旧媒体编号以维持外部引用稳定。
     * @param files 路径校验组件，用于确认目标文件真实存在
     * @param oldId 缺失条目的媒体编号（保留方）
     * @param newId 在库目标条目的媒体编号（被合并/删除方）
     * @throws IOException 目标文件校验失败时以冲突形式抛出（经 relinkConflict 转换）
     */
    void relink(LibraryFiles files, String oldId, String newId) throws IOException {
        // 前置校验：两 id 必须存在且不同；否则直接冲突。
        if (oldId == null || newId == null || oldId.equals(newId)) throw relinkConflict();
        Path root = files.root();
        transactions.executeWithoutResult(status -> {
        // 旧条目必须确为缺失状态，防止拿可用条目做合并。
            var oldRows = jdbc.queryForList("SELECT relative_path,format FROM media WHERE id=? AND available=0", oldId);
        // 新条目必须仍在库内，作为可定位到的真实文件。
            var newRows = jdbc.queryForList("SELECT relative_path,format FROM media WHERE id=? AND available=1", newId);
            if (oldRows.isEmpty() || newRows.isEmpty()) throw relinkConflict();
            var old = oldRows.getFirst();
            var replacement = newRows.getFirst();
            String oldPath = (String) old.get("relative_path");
            String newPath = (String) replacement.get("relative_path");
        // 类型一致且旧路径在磁盘上确已不存在才允许继续；旧文件还在说明并非同一文件的移动。
            if (!LibraryFiles.kind((String) old.get("format")).equals(LibraryFiles.kind((String) replacement.get("format")))
                    || !Files.notExists(root.resolve(oldPath))) throw relinkConflict();
        // 反向确认新路径能解析到真实可读文件，避免把进度挂到已失效的目标。
            try {
                if (files.find(newPath).isEmpty()) throw relinkConflict();
            } catch (IOException exception) {
                throw relinkConflict();
            }
        // 合并收藏：把新条目的收藏补到旧条目（OR IGNORE 去重），保留原有 created_at。
            jdbc.update("""
                    INSERT OR IGNORE INTO media_favorite(media_id,created_at)
                    SELECT ?,created_at FROM media_favorite WHERE media_id=?
                    """, oldId, newId);
        // 合并播放进度：仅当新条目进度更新时才覆盖，避免用旧数据回退；session_id 清空。
            jdbc.update("""
                    INSERT INTO media_progress(media_id,position_ms,duration_ms,watched,updated_at,source,session_id)
                    SELECT ?,position_ms,duration_ms,watched,updated_at,source,NULL FROM media_progress WHERE media_id=?
                    ON CONFLICT(media_id) DO UPDATE SET position_ms=excluded.position_ms,duration_ms=excluded.duration_ms,
                    watched=excluded.watched,updated_at=excluded.updated_at,source=excluded.source,session_id=NULL
                    WHERE excluded.updated_at>media_progress.updated_at
                    """, oldId, newId);
        // 旧条目的续播会话作废，防止指向已合并前的会话。
            jdbc.update("UPDATE media_progress SET session_id=NULL WHERE media_id=?", oldId);
        // 播放历史改挂到保留的旧 id，保持历史连续。
            jdbc.update("UPDATE playback_history SET media_id=? WHERE media_id=?", oldId, newId);
        // 删除新 id 的收藏与进度，避免与已合并到旧 id 的数据重复。
            jdbc.update("DELETE FROM media_favorite WHERE media_id=?", newId);
            jdbc.update("DELETE FROM media_progress WHERE media_id=?", newId);
        // 阅读进度同样按 updated_at 取较新者合并到旧 id。
            jdbc.update("""
                    INSERT INTO reader_progress(media_id,revision,page_id,text_offset,encoding,updated_at)
                    SELECT ?,revision,page_id,text_offset,encoding,updated_at FROM reader_progress WHERE media_id=?
                    ON CONFLICT(media_id) DO UPDATE SET revision=excluded.revision,page_id=excluded.page_id,
                    text_offset=excluded.text_offset,encoding=excluded.encoding,updated_at=excluded.updated_at
                    WHERE excluded.updated_at > reader_progress.updated_at
                    """, oldId, newId);
            jdbc.update("DELETE FROM reader_progress WHERE media_id=?", newId);
        // 双方播放票据一并清理：重关联后旧票据对应的路径与文件已失效。
            jdbc.update("DELETE FROM playback_ticket WHERE media_id IN (?,?)", oldId, newId);
            // 释放目标路径后复制索引字段，并在同一事务中保留原媒体编号。
        // 先给新 id 换一个临时唯一路径，释放 newPath 上的唯一约束，
        // 否则下一步把旧 id 改成 newPath 会触发 relative_path 冲突。
            jdbc.update("UPDATE media SET relative_path=? WHERE id=?", "relink:" + UUID.randomUUID(), newId);
        // 把新条目的全部索引字段复制到旧 id 并占用 newPath，保留旧媒体编号不变。
            jdbc.update("""
                    UPDATE media SET relative_path=?, (title,format,size_bytes,modified_at,probe_status,metadata_json,
                    available,last_seen_scan,parent_path,file_identity) =
                    (SELECT title,format,size_bytes,modified_at,probe_status,metadata_json,available,last_seen_scan,
                    parent_path,file_identity FROM media WHERE id=?) WHERE id=?
                    """, newPath, newId, oldId);
        // 字段已迁走，删除被合并的新条目；旧 id 自此代表新路径上的文件。
            jdbc.update("DELETE FROM media WHERE id=?", newId);
        });
    }

    /**
     * 构造重关联冲突异常（HTTP 409）。
     * @return 带中文提示的 ResponseStatusException
     */
    private static ResponseStatusException relinkConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "只能将缺失条目关联到仍在库内的同类文件。请刷新后重试。");
    }

    /**
     * 把 ResultSet 当前行映射为 MediaItem，并反序列化 metadata_json。
     * 流地址固定拼为 /api/media/{id}/stream；kind 由 format 推导。
     * @param row 结果集
     * @param index 行号（JdbcTemplate RowMapper 提供，此处未使用）
     * @return 映射后的 MediaItem
     * @throws SQLException 读取列失败时抛出
     */
    private MediaItem readItem(ResultSet row, int index) throws SQLException {
        String id = row.getString("id");
        String details = row.getString("metadata_json");
        // metadata_json 为 NULL 时保持 null，避免把空串交给反序列化。
        MediaMetadata metadata = details == null ? null : json.readValue(details, MediaMetadata.class);
        String format = row.getString("format");
        return new MediaItem(id, row.getString("title"), format,
                row.getLong("size_bytes"), row.getLong("modified_at"), row.getString("probe_status"),
                metadata, "/api/media/" + id + "/stream", LibraryFiles.kind(format));
    }

    /** 目录列表用的媒体引用：仅含编号与标题，配合自然排序展示。 */
    record AudioReference(String id, String title) {
    }

    /** 重关联候选项：编号、标题、相对路径与展示类型（kind）。 */
    record RelinkEntry(String id, String title, String path, String kind) {
    }

    /** 分页检索结果：当前页条目、总命中数、页码与每页大小。 */
    record MediaPage(List<MediaItem> items, long total, int page, int size) {
    }
}
