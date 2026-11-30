package com.venus.stream.media;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 收藏夹中 ZIP/EPUB 的「是不是漫画包」分类缓存，供收藏专栏按 video/audio/comic/novel 分组展示。
 *
 * <p>架构位置：Spring {@code @Service}。{@link PersonalController#shelf} 左连接 favorite_archive_type 表
 * 取得分类，并在发现存在待分类条目（{@link #hasPending()}）时调用 {@link #schedule()} 安排后台任务。
 * 真正的「是不是纯图片漫画包」判断完全复用 {@link ReaderContent#archive} 的结果，本类不重复实现压缩包识别逻辑。
 *
 * <p>设计取舍：压缩包识别需要解压扫描，代价高且发生在请求线程会影响列表响应，因此放到单线程池异步处理；
 * 分类结果按「格式 + 字节数 + 修改时间」组成的 revision 缓存，文件被替换后自动失效重新分类。
 *
 * <p>并发约束：{@link #queued} 保证同一时间只有一个分类任务排队或运行，避免重复扫描同一批收藏；
 * 状态最终一致——列表首次可能返回 classificationPending=true，后台任务完成后下次请求即可按专栏筛选。
 */
@Service
final class FavoriteArchives {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(FavoriteArchives.class);

    /**
     * 供 PersonalController 复用的 SQL 片段：按媒体版本左连接分类缓存。
     *
     * <p>连接条件同时匹配 media_id、zip/epub 格式与 revision 三元组；revision 不一致时连接不到缓存行，
     * 该收藏即被判定为「待分类」。把片段集中在此，避免列表查询与待办检查两处 JOIN 条件漂移。
     */
    static final String JOIN = """
            LEFT JOIN favorite_archive_type c ON c.media_id=m.id AND m.format IN ('zip','epub')
                AND c.revision=(m.format || ':' || m.size_bytes || ':' || m.modified_at)
            """;

    /**
     * 待分类收藏的公共 WHERE 片段：可用、格式为 zip/epub、且缓存中无匹配版本。
     * 与 JOIN 拼接后同时服务于 EXISTS 检查与批量查询，保证「哪些算待办」只有一处定义。
     */
    private static final String PENDING = """
            FROM media_favorite f JOIN media m ON m.id=f.media_id
            """ + JOIN + " WHERE m.available=1 AND m.format IN ('zip','epub') AND c.media_id IS NULL";

    /** JDBC 模板：查询待分类收藏并写回分类结果。 */
    private final JdbcTemplate jdbc;
    /** 阅读器内容服务：复用它对压缩包的解析与 imageArchive 判断。 */
    private final ReaderContent reader;
    /** 任务排队标记，compareAndSet 保证同一时刻最多一个分类任务在队列或执行中。 */
    private final AtomicBoolean queued = new AtomicBoolean();
    /** 单线程后台执行器：分类是 CPU/IO 密集且无需并行，单线程也降低对媒体目录的并发压力。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /**
     * 构造器由 Spring 调用；本类无请求级可变状态，唯一的可变标记是线程安全的 AtomicBoolean。
     *
     * @param jdbc JDBC 模板
     * @param reader 阅读器内容服务，用于判断压缩包是否为漫画
     */
    FavoriteArchives(JdbcTemplate jdbc, ReaderContent reader) {
        this.jdbc = jdbc;
        this.reader = reader;
    }

    /**
     * 是否还有未分类的收藏压缩包。
     *
     * <p>用 SELECT EXISTS 而非 COUNT，数据库可在找到第一行后立即返回；结果同时作为响应中的
     * classificationPending 标志，提示前端稍后刷新以拿到完整专栏数据。
     *
     * @return 存在待分类条目时返回 true
     */
    boolean hasPending() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 " + PENDING + ")", Boolean.class));
    }

    /**
     * 安排一次后台分类任务；已有任务在队列或执行中时直接返回，避免重复排队。
     *
     * <p>每批最多处理 64 项并按收藏时间倒序，优先分类最近加入的收藏；一轮只处理一批，
     * 若仍有待办需由后续列表请求再次触发。循环内检查中断标志，配合容器关闭时的 shutdownNow 尽快退出。
     * 分类失败只记 warn 日志并把该项标记为「非漫画」，不影响其余条目，也不影响在线请求。
     */
    void schedule() {
        if (!queued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            try {
                // 只取一版待办快照：优先最新收藏，用 LIMIT 控制单次任务时长。
                List<Candidate> batch = jdbc.query("SELECT m.id, m.format, (m.size_bytes || ':' || m.modified_at) " + PENDING
                                + " ORDER BY f.created_at DESC, m.id LIMIT 64",
                        (row, index) -> new Candidate(row.getString(1), row.getString(2), row.getString(3)));
                for (Candidate item : batch) {
                    // 关闭服务时立即停止，避免分类任务拖慢停机。
                    if (Thread.currentThread().isInterrupted()) break;
                    classify(item);
                }
            } catch (RuntimeException exception) {
                LOG.warn("暂时无法识别收藏里的漫画包。", exception);
            } finally {
                // 必须复位，否则后续收藏将永远得不到分类机会。
                queued.set(false);
            }
        });
    }

    /**
     * 对单个收藏压缩包分类并写回缓存。
     *
     * <p>先重新读取当前索引版本并与快照比对：扫描可能在此期间写回了新版本，此时跳过本项，
     * 让下一轮基于新版本重新分类，避免把新文件的结果记到旧索引上。
     * 解析抛 IOException/ResponseStatusException（损坏、加密、超限）时按「非漫画」处理，
     * 使坏包也不会卡住后续分类任务。
     *
     * <p>写回 SQL 的 WHERE 再次校验 id、格式与 revision，并配合 ON CONFLICT 更新，
     * 保证并发扫描替换文件时不会把旧版本的分类结果覆盖到新版本上。
     *
     * @param item 待分类候选：媒体 id、格式与版本快照
     */
    private void classify(Candidate item) {
        boolean comic;
        try {
            var source = reader.source(item.id());
            // 扫描写回新版本后再判断，避免将新文件的结果记到旧索引上。
            if (!item.revision().equals(source.revision()) || !item.format().equals(source.item().format())) return;
            comic = reader.archive(source).imageArchive();
        } catch (IOException | ResponseStatusException exception) {
            comic = false;
        }
        jdbc.update("""
                INSERT INTO favorite_archive_type(media_id, revision, comic)
                SELECT id, ?, ? FROM media WHERE id=? AND format=? AND (size_bytes || ':' || modified_at)=?
                ON CONFLICT(media_id) DO UPDATE SET revision=excluded.revision, comic=excluded.comic
                """, item.format() + ':' + item.revision(), comic ? 1 : 0, item.id(), item.format(), item.revision());
    }

    /**
     * 容器销毁时中断后台分类任务，避免非守护线程阻止 JVM 退出。
     */
    @PreDestroy
    void close() {
        worker.shutdownNow();
    }

    /**
     * 待分类候选的快照：id 媒体编号，format 压缩包格式，revision 为「字节数:修改时间」。
     * 需要在异步处理结束时与实时索引比对，防止版本漂移。
     */
    private record Candidate(String id, String format, String revision) { }
}
