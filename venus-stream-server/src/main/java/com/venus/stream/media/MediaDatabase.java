package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.sql.SQLException;
import java.util.Set;
import java.util.TreeSet;

import com.venus.stream.VenusProperties;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * SQLite 数据源与结构迁移的配置类，是服务端访问媒体库的唯一装配点。
 *
 * <p>架构位置：作为 Spring 的 Configuration，本类以 4 个 Bean 暴露 databaseLock（进程级文件锁）、
 * mediaDataSource（数据源兼迁移入口）、mediaJdbc 与 mediaTransactions，供 MediaIndex、FolderIndex、
 * LibraryRootChange 等仓储层注入；DatabaseBackups 提供备份/校验/文件锁的静态能力，VenusProperties 提供配置。
 *
 * <p>设计取舍：把「拿到文件锁」做成独立 Bean 并作为 mediaDataSource 的入参，是利用 Spring Bean 的依赖顺序
 * 保证先占锁、后开库，避免两个进程同时读写同一个 SQLite 文件；把结构迁移一并放在创建 DataSource 的方法里，
 * 是为了让「库可用」成为 Bean 就绪的前提，任何业务组件拿到的都是已迁移完成的连接。
 *
 * <p>并发与幂等约束：databaseLock 在整个容器生命周期内持有 database.lock 独占锁（容器关闭时才释放），
 * 单进程内所有连接共享该锁；迁移以 PRAGMA user_version 为版本游标逐级推进且置于事务中，可重复执行而不重复建表；
 * SQLite 连接设置 5 秒 busy_timeout、强制外键、WAL 日志模式，兼顾单写多读与备份时的在线一致性。
 */
@Configuration
class MediaDatabase {

    /**
     * 创建进程级互斥锁：在 dataDir 下打开 database.lock 并尝试获取独占文件锁。
     *
     * <p>该 Bean 被 mediaDataSource 依赖，因此一定先于数据源创建；返回的 FileChannel 由 Spring 容器持有，
     * 直到容器关闭才 close 并释放锁，从而在整个进程生命周期内阻止第二个 VenusStream 实例打开同一数据目录。
     *
     * @param properties 全局配置，以 dataDir 定位数据目录；路径会先做绝对路径化与规范化。
     * @return 已成功加锁的 FileChannel；调用方不应自行关闭，交由容器在销毁阶段释放。
     * @throws IOException 数据目录无法创建、锁文件打不开，或锁已被其它进程持有（此时关闭通道并抛出，
     *                     附带「数据库已被另一个 VenusStream 进程打开」的提示）。
     */
    @Bean
    FileChannel databaseLock(VenusProperties properties) throws IOException {
        // lockChannel 会在数据目录创建 database.lock 并以 CREATE/WRITE 方式打开；tryLock 请求的是跨进程独占锁，
        // 这正是防止「两个 VenusStream 进程同时写同一个 SQLite 库」的关键：SQLite 自身的锁以连接为单位，
        // 不足以阻止另一进程在 WAL 模式下并发写入甚至覆盖库文件。
        var channel = DatabaseBackups.lockChannel(properties.dataDir().toAbsolutePath().normalize());
        // 加锁成功即把通道交给容器长期持有；失败说明已有实例在运行，必须关闭刚打开的通道再快速失败，
        // 否则会留下一个未加锁却已占用的文件句柄。
        if (channel.tryLock() != null) return channel;
        channel.close();
        throw new IOException("数据库已被另一个 VenusStream 进程打开。");
    }

    /**
     * 创建并初始化 SQLite 数据源：建目录、配置连接参数、执行幂等建表与逐级结构迁移，最后应用资源库切换。
     *
     * <p>执行顺序有意为之：先由入参 databaseLock 保证已持有进程锁，再探测现有库版本、拒绝来自更新版本的库、
     * 对需要升级的旧库先做 upgrade 快照，随后切换到 WAL、执行基础建表脚本，并在单个事务内按 user_version
     * 逐级迁移；迁移完成后才调用 LibraryRootChange.apply 处理资源库切换，保证切换发生在结构已就绪的库上。
     *
     * @param properties 提供 dataDir、mediaRoot 及切换资源库所需的三个配置字段。
     * @param databaseLock 仅用于建立依赖顺序，确保本方法执行时进程锁已被持有；方法内不直接使用该通道。
     * @return 已完成迁移、可被各仓储层共用的 SQLiteDataSource。
     * @throws IOException 数据目录创建、升级前快照或资源库切换时的目录校验失败。
     * @throws SQLException 连接参数、建表脚本或迁移 SQL 执行失败。
     * @throws IllegalStateException 现有库的 user_version 高于本程序支持的 SCHEMA 时抛出，拒绝用旧程序打开新库以免破坏数据。
     */
    @Bean
    SQLiteDataSource mediaDataSource(VenusProperties properties, FileChannel databaseLock) throws IOException, SQLException {
        // dataDir 统一做绝对路径化与规范化，后续所有路径（库文件、database.lock、backups/）都基于同一基准，
        // 避免因相对路径或 .. 造成锁文件与库文件落在不同目录、互斥失效。
        Path directory = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize());
        // existing 表示本次启动前库文件是否已存在：它决定「升级前是否值得做快照」以及切换资源库时是否视作换库，
        // 全新安装没有旧数据可丢，因此无需快照。
        boolean existing = Files.isRegularFile(directory.resolve(DatabaseBackups.DATABASE));
        SQLiteConfig config = new SQLiteConfig();
        // busy_timeout 取 5 秒：SQLite 同一时刻只允许一个写者，自动备份的 VACUUM INTO 与业务写入可能短暂争用，
        // 给写锁一点等待余量即可消化偶发冲突；设得更长会让前台请求卡顿，设得更短则备份频繁失败。
        config.setBusyTimeout(5000);
        // 显式开启外键约束：SQLite 默认关闭且该开关是按连接生效的，若不设置，media_favorite 等表的引用约束
        // 形同虚设，删除或清理库时可能留下孤儿记录。
        config.enforceForeignKeys(true);
        SQLiteDataSource source = new SQLiteDataSource(config);
        // 库文件固定落在数据目录下；WAL 模式会额外生成 -wal/-shm 伴随文件，恢复时需一并清理。
        source.setUrl("jdbc:sqlite:" + directory.resolve("venusstream.sqlite"));
        JdbcTemplate jdbc = new JdbcTemplate(source);
        // 先读一次 user_version 作为「升级前版本」，用于判断库新旧与是否需要升级快照。
        int prior = jdbc.queryForObject("PRAGMA user_version", Integer.class);
        // 版本高于本程序支持的 SCHEMA，说明库由更新版本创建，旧程序的结构假设可能不成立，必须拒绝降级打开。
        if (prior > DatabaseBackups.SCHEMA) throw new IllegalStateException("当前数据库来自较新的 VenusStream 版本。");
        // 仅当确有旧库且版本落后时才在改动前生成 upgrade 快照：迁移包含 ALTER TABLE 等不可逆 DDL，
        // 一旦中途失败或结果不符可据此快照回滚；全新库没有数据可丢，故跳过以省下一次全量复制。
        if (existing && prior < DatabaseBackups.SCHEMA) DatabaseBackups.snapshot(directory, "upgrade");
        // 切到 WAL：写操作追加到 -wal 而非直接改主库，读不阻塞写，且 VACUUM INTO 能在库在线时取得一致快照；
        // 代价是需要维护 -wal/-shm 文件，恢复前必须执行检查点并删除它们。
        jdbc.queryForObject("PRAGMA journal_mode=WAL", String.class);
        // media.sql 全是 CREATE TABLE/INDEX IF NOT EXISTS，可重复执行，负责补出任何版本都需要的 media 基础表；
        // 它放在事务外，是因为建表脚本本身幂等，且后续迁移事务里还要对它 ALTER TABLE 加列。
        new ResourceDatabasePopulator(new ClassPathResource("db/media.sql")).execute(source);
        TransactionTemplate tx = new TransactionTemplate(new JdbcTransactionManager(source));
        // 迁移整体放在一个事务里：SQLite 的 DDL 可回滚，任一步失败则整批撤销且 user_version 不推进，
        // 下次启动会从头重试；这样「迁移只做一半」的中间状态不会落盘。
        tx.executeWithoutResult(status -> {
            // 事务内只读取一次版本：后续用一组递增的 if (version < N) 逐级推进，每级末尾把 user_version 提到 N。
            // 幂等来自于「版本是持久化的进度游标」：旧库 version=2 时只执行 3/4/5 级，全新库 version=0 时全部执行，
            // 已经到 SCHEMA 的库一级都不进；重复启动不会重复 ALTER TABLE 或 CREATE INDEX。
            int version = jdbc.queryForObject("PRAGMA user_version", Integer.class);
            // v2：补出 parent_path 列与目录索引，并把旧数据回填，使文件夹浏览可用。
            if (version < 2) {
                new ResourceDatabasePopulator(new ClassPathResource("db/upgrade.sql")).execute(source);
                jdbc.execute("ALTER TABLE media ADD COLUMN parent_path TEXT NOT NULL DEFAULT ''");
                jdbc.execute("CREATE INDEX idx_media_parent ON media (available, parent_path)");
                // v2 新引入 parent_path 与 library_folder 表，旧记录这两部分都是空的：restoreFolders 逐条根据
                // relative_path 计算并回填 parent_path，同时收集所有可用文件的祖先目录写入目录索引，
                // 让升级后的库无需重新全盘扫描就能正常按文件夹浏览。
                restoreFolders(jdbc);
                // 每级末把版本推进到该级编号，是幂等的关键：只有成功走完整级才落盘新版本，
                // 下一级以同一个 version 变量继续判断是否执行，失败则由事务整体回滚。
                jdbc.execute("PRAGMA user_version=2");
            }
            // v3：为媒体记录增加 file_identity，供文件移动/改名后按内容身份重新关联，避免重复入库。
            if (version < 3) {
                jdbc.execute("ALTER TABLE media ADD COLUMN file_identity TEXT");
                jdbc.execute("CREATE INDEX idx_media_file_identity ON media(file_identity)");
                jdbc.execute("PRAGMA user_version=3");
            }
            // v4：记录播放来自哪台设备，并新建 app_device 表保存设备凭据（token_hash 唯一）。
            if (version < 4) {
                jdbc.execute("ALTER TABLE playback_history ADD COLUMN device_id TEXT");
                jdbc.execute("""
                        CREATE TABLE app_device (
                            id TEXT PRIMARY KEY,
                            name TEXT NOT NULL,
                            token_hash TEXT NOT NULL UNIQUE,
                            created_at INTEGER NOT NULL
                        )
                        """);
                jdbc.execute("PRAGMA user_version=4");
            }
            // v5：新增阅读进度表，media_id 外键指向 media，并按 updated_at 建降序索引便于取最近阅读。
            if (version < 5) {
                jdbc.execute("""
                        CREATE TABLE reader_progress (
                            media_id TEXT PRIMARY KEY REFERENCES media(id),
                            revision TEXT NOT NULL,
                            page_id TEXT,
                            text_offset INTEGER,
                            encoding TEXT,
                            updated_at INTEGER NOT NULL
                        )
                        """);
                jdbc.execute("CREATE INDEX idx_reader_updated_at ON reader_progress(updated_at DESC)");
                jdbc.execute("PRAGMA user_version=5");
            }
        });
        // 迁移完成后、扫描启动前应用「切换资源库」：传入新旧根目录、幂等请求 id 与是否清空旧记录，
        // 并把 existing（是否原有库）一并交出，由 LibraryRootChange 决定是否备份、清理记录或改标旧索引。
        // libraryChangeClearRecords 用 !Boolean.FALSE.equals(...) 求值，未配置(null)时按「清空」处理。
        LibraryRootChange.apply(directory, properties.mediaRoot(), properties.previousLibraryRoot(),
                properties.libraryChangeId(), !Boolean.FALSE.equals(properties.libraryChangeClearRecords()),
                existing, jdbc, tx);
        return source;
    }

    /**
     * 暴露供业务层直接执行 SQL 的 JdbcTemplate，绑定到同一个 SQLiteDataSource。
     *
     * @param source 由 mediaDataSource 创建并已完成迁移的数据源；Spring 按类型注入。
     * @return 新建的 JdbcTemplate；无状态、可共享，异常由 Spring 统一翻译为 DataAccessException。
     */
    @Bean
    JdbcTemplate mediaJdbc(SQLiteDataSource source) {
        return new JdbcTemplate(source);
    }

    /**
     * 暴露编程式事务模板，供需要把多步写操作包在一个事务里的仓储使用。
     *
     * @param source 同一个数据源，保证事务管理器与 JdbcTemplate 看到的是同一组连接与 WAL 状态。
     * @return 基于 JdbcTransactionManager 的 TransactionTemplate。
     */
    @Bean
    TransactionTemplate mediaTransactions(SQLiteDataSource source) {
        return new TransactionTemplate(new JdbcTransactionManager(source));
    }

    /**
     * v2 迁移的补数据步骤：为历史媒体记录回填 parent_path，并把可用文件涉及的目录写入 library_folder 索引。
     *
     * <p>只在从 v1 升到 v2 时调用一次；遍历的是 media 表的现有行，因此必须兼容「目录层级缺失、旧路径无父列」的状态。
     *
     * @param jdbc 用于查询与更新的模板；调用发生在迁移事务内，故这里的逐条 UPDATE 与随后写入目录索引同属一个事务。
     */
    private static void restoreFolders(JdbcTemplate jdbc) {
        // TreeSet 既去重又保证确定顺序：同一祖先目录会被多个文件重复命中，只需记一次；有序也让写入顺序稳定。
        Set<String> folders = new TreeSet<>();
        // 以空串代表根目录，并作为向上回溯的终止哨兵；目录索引的根条目必须存在，面包屑导航才有起点。
        folders.add("");
        // 先把结果集完整映射成 List 再遍历（而非在结果集仍打开时写库），避免同一连接上读写交错导致锁冲突；
        // 每行只取 relative_path 与 available，封装成轻量 LegacyEntry。
        jdbc.query("SELECT relative_path,available FROM media", (row, index) ->
                new LegacyEntry(row.getString(1), row.getBoolean(2))).forEach(entry -> {
                    String parent = FolderIndex.parentOf(entry.path());
                    jdbc.update("UPDATE media SET parent_path=? WHERE relative_path=?", parent, entry.path());
                    if (entry.available()) {
                        // 只对仍可用的文件向上收集祖先目录。folders.add 返回 false 表示这个祖先此前已收录，
                        // 其更上层必然也已收录，可立即剪枝；parent.isEmpty() 则保证回溯到根就停，不会无限循环。
                        while (folders.add(parent) && !parent.isEmpty()) {
                            parent = FolderIndex.parentOf(parent);
                        }
                    }
                });
        // 把收集到的目录一次性写入索引：modifiedAt 传 0（迁移不掌握真实目录时间）、scanId 标为 "migration"
        // 以区别于正常扫描，避免这些条目被当成「本轮未见」而被误标为缺失。
        folders.forEach(folder -> FolderIndex.remember(jdbc, folder, 0, "migration"));
    }

    /**
     * restoreFolders 遍历时的中间载体，仅承载一条旧 media 行所需的最小信息。
     *
     * <p>定义为私有 record 而非复用 MediaItem，是因为迁移阶段只需要路径与可用标记，
     * 且此时 parent_path 等新版列尚未回填，构造完整领域对象既不可能也无必要。
     *
     * @param path media.relative_path，相对于资源库根目录的路径；非空。
     * @param available media.available 是否为 1；原始 boolean，无空值语义，决定是否为该文件收集祖先目录。
     */
    private record LegacyEntry(String path, boolean available) {
    }
}
