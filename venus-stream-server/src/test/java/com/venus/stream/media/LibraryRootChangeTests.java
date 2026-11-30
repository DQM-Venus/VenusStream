package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 资源库根目录切换（换库）的集成测试：验收 MediaDatabase + LibraryRootChange + DatabaseBackups
 * 在真实 SQLite 文件上的两条分支行为、账户/设备保留与幂等保护。
 *
 * <p>【验收层级】不启动 Spring 容器、不发真实 HTTP，但使用真实 SQLite 数据库文件（@TempDir 下
 * 的媒体/数据目录）与真实 MediaDatabase、DatabaseBackups、MediaIndex，通过 JdbcTemplate 直接读写表；
 * 不使用 @MockitoBean，也不依赖 @DynamicPropertySource。@TempDir home 提供隔离的临时主目录，
 * 避免污染开发机上的真实库。
 *
 * <p>【为什么这样测】换库是破坏性且必须幂等的操作：既要验证「清记录」分支确实清空收藏/进度/历史/
 * 票据/媒体/目录/已完成上传，又要验证「保留记录」分支能凭 file_identity 把同一文件重关联回原媒体
 * 编号；还要确认账户(library_owner)与设备(app_device)始终保留、write_path 被重置、切换前备份只
 * 生成一份且对同一请求幂等。这些跨表、跨组件行为必须用真实数据库串起来才能验准。
 */
class LibraryRootChangeTests {
    // 换库时需关注的用户数据表：清记录分支应清空、保留分支应保留（收藏、进度、历史、阅读进度、匿名票据）。
    private static final List<String> RECORDS = List.of("media_favorite", "media_progress", "playback_history",
            "reader_progress", "playback_ticket");

    // 临时主目录：其下再建「旧库/新库/数据」三个子目录，隔离每轮测试的真实 SQLite 与备份文件。
    @TempDir
    Path home;

    /**
     * 验收「清记录」分支：换到不同根目录后一次性清空索引与全部用户记录，但保留账户与设备，且备份幂等。
     * 前置：在旧库上 seed 出 media 及各类记录、1 个账户、1 个设备、1 条 completed_upload；用带
     * requestId + previousRoot 且 clear=null 的 change 选项重新打开数据源——null 经
     * !Boolean.FALSE.equals(...) 求值为清空，触发 LibraryRootChange 的「清记录」分支。
     * 断言意图：RECORDS 五表、media、library_folder、completed_upload 全为 0；library_owner 仍为 1
     * 且 write_path 被置 NULL（旧落点作废）；app_device 仍为 1（账户与设备不随库清除）。切换前备份
     * 恰好 1 份且其中 media_favorite 有 1 行（快照保留旧数据）；再插入新收藏并再次用同一 change 打开
     * 数据源后，备份数量仍为 1、新收藏仍在，证明换库/备份对同一 requestId 幂等、不会二次改写。
     * @throws Exception 文件、数据库或备份操作异常
     */
    @Test
    void clearsRecordsAndRebuildsTheIndexOnceWhileKeepingAccountAndDevices() throws Exception {
        Path oldRoot = Files.createDirectory(home.resolve("旧库"));
        Path newRoot = Files.createDirectory(home.resolve("新库"));
        Path data = home.resolve("数据");
        var database = new MediaDatabase();
        // change 带新 requestId 与旧根目录且 clear=null → 按「清空记录」处理，重新打开数据源即触发换库。
        var change = options(newRoot, data, UUID.randomUUID(), oldRoot, null);
        // 先取跨进程文件锁，再在旧库配置下建数据源并 seed 出初始数据。
        try (var lock = database.databaseLock(options(oldRoot, data, null, null, null))) {
            var jdbc = database.mediaJdbc(database.mediaDataSource(options(oldRoot, data, null, null, null), lock));
            seed(jdbc);

            jdbc = database.mediaJdbc(database.mediaDataSource(change, lock));
            // 清记录分支：五张用户数据表、媒体/目录/已完成上传全部清零。
            for (String table : RECORDS) assertThat(count(jdbc, table)).isZero();
            assertThat(count(jdbc, "media")).isZero();
            assertThat(count(jdbc, "library_folder")).isZero();
            assertThat(count(jdbc, "completed_upload")).isZero();
            // 账户与设备必须保留；write_path 置空，避免继续往旧的上传落点写入。
            assertThat(count(jdbc, "library_owner")).isOne();
            assertThat(jdbc.queryForObject("SELECT write_path FROM library_owner", String.class)).isNull();
            assertThat(count(jdbc, "app_device")).isOne();

            // 切换前备份：确认只生成一份 manual 快照，且其中保留了旧的收藏数据。
            var backups = new DatabaseBackups(change);
            try {
                assertThat(backups.list()).hasSize(1);
                Path snapshot = data.resolve("backups").resolve(backups.list().getFirst().name());
                try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + snapshot.toUri() + "?mode=ro");
                     var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT count(*) FROM media_favorite")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isOne();
                }
                // 再次用同一 change(requestId) 打开数据源：幂等标记应阻止二次改写与二次备份。
                insertMedia(jdbc, "new");
                jdbc.update("INSERT INTO media_favorite VALUES ('new', 2)");
                database.mediaDataSource(change, lock);
                // 新插入的收藏仍在、备份仍只有一份，证明重复请求不会重建索引或重复快照。
                assertThat(count(jdbc, "media_favorite")).isOne();
                assertThat(backups.list()).hasSize(1);
            } finally {
                backups.close();
            }
        }
    }

    /**
     * 验收「保留记录」分支：只有 file_identity 匹配同一文件时，才把旧记录重关联回原媒体编号。
     * 前置：在旧库 seed 出文件身份为 original-file 的媒体及收藏/历史/阅读进度；新库写入内容不同的
     * 「同名.txt」与原文件「移入.txt」，并用 clear=false 触发保留分支（旧路径被挪到「旧索引」前缀
     * 并置 available=0，等待扫描按文件身份重关联）。
     * 断言意图：把「同名.txt」识别为 other-file 时，收藏仍为 1 但按旧 id 已查不到（文件身份不同，
     * 不误关联）；把「移入.txt」识别为 original-file 并 markSeen 后，旧 id 的 relative_path 重新指向
     * 「移入.txt」，且 playback_history、reader_progress 仍各为 1——证明记录被保留且仅在文件身份
     * 一致时重关联。
     * @throws Exception 文件、数据库或索引操作异常
     */
    @Test
    void keepsRecordsOnlyOnTheSameFileWhenRequested() throws Exception {
        Path oldRoot = Files.createDirectory(home.resolve("旧库"));
        Path newRoot = Files.createDirectory(home.resolve("新库"));
        Path data = home.resolve("数据");
        // 「同名.txt」内容不同、「移入.txt」才是原文件：用于区分文件身份匹配与仅路径同名两种情况。
        Files.writeString(newRoot.resolve("同名.txt"), "另一份文件");
        Files.writeString(newRoot.resolve("移入.txt"), "原来的文件");
        var database = new MediaDatabase();
        try (var lock = database.databaseLock(options(oldRoot, data, null, null, null))) {
            var jdbc = database.mediaJdbc(database.mediaDataSource(options(oldRoot, data, null, null, null), lock));
            seed(jdbc);
            // clear=false 触发保留分支：旧条目退出可用索引、等待按 file_identity 重关联，记录不清空。
            var newSource = database.mediaDataSource(options(newRoot, data, UUID.randomUUID(), oldRoot, false), lock);
            var index = new MediaIndex(newSource, new ObjectMapper());
            // 身份为 other-file（与旧条目 original-file 不符）：不应把同名但不同的文件关联到旧 id。
            index.identify(newRoot, "同名.txt", "other-file");
            assertThat(count(jdbc, "media_favorite")).isOne();
            assertThat(index.find("original")).isEmpty();
            // 身份匹配 original-file：把「移入.txt」重关联回旧 id，并 markSeen 恢复可用。
            index.identify(newRoot, "移入.txt", "original-file");
            index.markSeen("移入.txt", "scan");
            // 重关联后旧 id 指向「移入.txt」，收藏/历史/阅读进度等记录被完整保留。
            assertThat(index.findPath("original")).contains("移入.txt");
            assertThat(count(jdbc, "playback_history")).isOne();
            assertThat(count(jdbc, "reader_progress")).isOne();
        }
    }

    /**
     * 构造换库测试用的 VenusProperties：固定 ffprobe/ffmpeg/超时等无关项，按需填入 requestId、
     * previousRoot 与 clearRecords 三个换库控制字段。
     * @param root 新/旧媒体库根
     * @param data 数据目录
     * @param request 换库幂等键，null 表示不触发换库
     * @param previous 旧根目录，null 表示无旧库
     * @param clear true/false/null 分别对应清空/保留/默认清空记录
     * @return 组装好的配置对象
     */
    private static VenusProperties options(Path root, Path data, UUID request, Path previous, Boolean clear) {
        return new VenusProperties(root, data, "ffprobe", Duration.ofSeconds(1), null, "ffmpeg", false,
                request, previous, clear);
    }

    /**
     * 返回指定表的行数，供各断言复用（table 为测试内部常量，非用户输入）。
     * @param jdbc 目标库的 JdbcTemplate
     * @param table 表名
     * @return 行数
     */
    private static int count(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }

    /**
     * 在旧库写入一套完整初始数据：一条媒体及其收藏、进度、历史、阅读进度、票据、账户、设备、
     * 已完成上传，作为换库前状态的基线。
     * @param jdbc 目标库的 JdbcTemplate
     */
    private static void seed(JdbcTemplate jdbc) {
        insertMedia(jdbc, "original");
        jdbc.update("INSERT INTO media_favorite VALUES ('original', 1)");
        jdbc.update("INSERT INTO media_progress VALUES ('original',1,10,0,1,'app',NULL)");
        jdbc.update("""
                INSERT INTO playback_history (id,media_id,started_at,updated_at,source)
                VALUES ('record','original',1,1,'app')
                """);
        jdbc.update("INSERT INTO reader_progress (media_id,revision,updated_at) VALUES ('original','old',1)");
        jdbc.update("INSERT INTO playback_ticket VALUES ('ticket','original',1)");
        jdbc.update("INSERT INTO library_owner VALUES (1,'读者','测试哈希','可写目录')");
        jdbc.update("INSERT INTO app_device VALUES ('device','平板','测试令牌哈希',1)");
        jdbc.update("INSERT INTO completed_upload VALUES ('upload')");
    }

    /**
     * 插入一条固定文件身份 original-file、相对路径「同名.txt」的媒体记录。
     * @param jdbc 目标库的 JdbcTemplate
     * @param id 媒体 id
     */
    private static void insertMedia(JdbcTemplate jdbc, String id) {
        jdbc.update("""
                INSERT INTO media (id,relative_path,title,format,size_bytes,modified_at,probe_status,
                    available,last_seen_scan,file_identity)
                VALUES (?,'同名.txt','同名','txt',10,1,'ready',1,'old','original-file')
                """, id);
    }
}
