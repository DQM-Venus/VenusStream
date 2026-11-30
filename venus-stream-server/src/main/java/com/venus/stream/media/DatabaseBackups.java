package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * 数据库备份、校验与恢复服务：负责生成一致性快照、定时轮转、按备份替换现有库。
 *
 * <p>架构位置：作为 Service 由 Spring 容器管理，构造时从 VenusProperties 取 dataDir；静态能力（snapshot、
 * restore、lockChannel、validate）同时被 MediaDatabase 的升级前快照、启动类的 --restore-db 分支以及
 * LibraryRootChange 的换库前备份直接复用，因此这些方法刻意做成静态、不依赖容器实例。
 *
 * <p>设计取舍：快照用 SQLite 的 VACUUM INTO 在线复制到临时 .part 文件，校验通过后才以 ATOMIC_MOVE 原子改名为
 * 正式备份，任何时刻 backups/ 里都不会出现「写了一半」的快照；文件名带前缀、13 位毫秒时间戳与随机后缀，
 * 既是分类依据又避免同毫秒并发冲突；恢复前先对现有库做 before-restore 快照，保证误恢复也可回退。
 *
 * <p>并发与生命周期约束：单线程调度器在 ApplicationReadyEvent 后启动、每小时跑一次 automatic，容器关闭时
 * shutdownNow 停止；create 与 automatic 加 synchronized 防止同一进程内快照任务相互覆盖，跨进程互斥则依赖
 * database.lock 文件锁；validate 全程以只读 immutable 方式打开，绝不改动被校验的备份文件。
 */
@Service
public class DatabaseBackups {
    // 主库文件名。所有路径（dataDir、backups/、database.lock、-wal/-shm）都围绕同一 basename 拼接，
    // 单独定义为常量避免各处硬编码字符串漂移；MediaDatabase 也用此常量判断「是否已有旧库」。
    static final String DATABASE = "venusstream.sqlite";
    // 本程序支持的最高数据库结构版本，与 MediaDatabase 中 PRAGMA user_version 的最终目标值一致。
    // validate 用它拒绝「来自更新版本」的备份，MediaDatabase 用它拒绝降级打开；新增迁移级时必须同步加一。
    static final int SCHEMA = 5;
    // 数据目录（已 toAbsolutePath().normalize()），backups/、database.lock 与库文件都相对它解析；
    // 刻意保留为 final 字段，使实例方法无需反复读取配置，且整个生命周期内基准目录不变。
    private final Path directory;
    // 单线程定时调度器：只跑 automatic 一个周期任务，单线程天然串行，避免定时快照与手动快照并发争用写锁；
    // 由 schedule() 在容器就绪后提交任务，由 close() 在销毁阶段 shutdownNow 停止。
    private final java.util.concurrent.ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    /**
     * 由 Spring 注入配置构造服务，仅确定数据目录基准路径。
     *
     * @param properties 全局配置，取 dataDir；此处只做路径规范化，不创建目录也不建立数据库连接，
     *                   目录与备份文件夹的实际创建推迟到 lockChannel/snapshot/list 首次需要时进行。
     */
    DatabaseBackups(VenusProperties properties) {
        directory = properties.dataDir().toAbsolutePath().normalize();
    }

    /**
     * 容器就绪后启动周期性自动备份，是备份调度的启动钩子。
     *
     * <p>监听 ApplicationReadyEvent 而非在构造器里启动，是为了让 DataSource、迁移与文件锁都已就绪后再跑快照，
     * 避免备份到一个尚未迁移完成的库。
     */
    @EventListener(ApplicationReadyEvent.class)
    void schedule() {
        // 首次延迟 2 秒给启动收尾留余量，之后以 fixedDelay 每次执行完成后再等 3600 秒（1 小时）；
        // 用固定延迟而非固定频率，配合 automatic 的 synchronized，保证任何时刻都不会有两个快照任务重叠。
        scheduler.scheduleWithFixedDelay(this::automatic, 2, 3600, TimeUnit.SECONDS);
    }

    /**
     * 容器销毁钩子：立即停止定时调度器，避免进程退出后仍有线程尝试写库。
     *
     * <p>用 shutdownNow 而非 shutdown，是为了尽快中断可能正在执行的快照；快照方法本身有 finally 清理 .part
     * 临时文件，且原子移动只在校验通过后发生，因此被中断时不会留下已发布的半成品备份。
     */
    @PreDestroy
    void close() {
        scheduler.shutdownNow();
    }

    /**
     * 列出 backups/ 下所有符合命名规范的快照，按创建时间从新到旧排序。
     *
     * <p>只认四类前缀与固定文件名格式，手动放入的其它文件会被忽略，避免把 .part 临时文件或用户文件当成备份删除。
     *
     * @return 不可变列表，元素为 Snapshot(filename, createdAt)；backups/ 不存在时返回空列表。
     * @throws IOException 列出目录失败时抛出；文件名已由正则约束，解析出的时间戳恒为合法毫秒值。
     */
    List<Snapshot> list() throws IOException {
        Path folder = directory.resolve("backups");
        if (!Files.isDirectory(folder)) return List.of();
        try (var paths = Files.list(folder)) {
            // 正则锁定命名规范：前缀限定 auto/manual/upgrade/before-restore，随后是 13 位毫秒时间戳、
            // 8 位十六进制随机串与 .sqlite 后缀；不符合的文件（包括 .part 暂存文件）一律不进入列表，
            // 因此它们既不会被展示也不会被 automatic 的淘汰逻辑误删。
            return paths.filter(Files::isRegularFile).map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("(auto|manual|upgrade|before-restore)-[0-9]{13}-[a-f0-9]{8}\\.sqlite"))
                    // 从文件名解析时间戳：before-restore 前缀自带一个连字符，split("-") 后时间落在第 2 段，
                    // 其余单段前缀落在第 1 段，故用 startsWith 选择下标；这里依赖「前缀连字符个数」这一约定。
                    .map(name -> new Snapshot(name, Instant.ofEpochMilli(Long.parseLong(name.split("-")[name.startsWith("before-restore") ? 2 : 1]))))
                    // 倒序排列让 getFirst() 恒为最新快照，automatic 判断「距上次是否超过一天」与 skip(7) 淘汰都依赖此顺序。
                    .sorted(Comparator.comparing(Snapshot::createdAt).reversed()).toList();
        }
    }

    /**
     * 手动创建一份快照（manual 前缀），供接口层主动触发备份。
     *
     * <p>加 synchronized 与 automatic 共用同一把实例锁，防止手动快照与定时快照同时 VACUUM INTO 争用 SQLite 写锁。
     *
     * @return 新生成的快照文件名与创建时间。
     * @throws IOException 备份目录/临时文件创建、移动或清理失败。
     * @throws SQLException 连接主库或 VACUUM INTO 执行失败（例如 5 秒 busy_timeout 内拿不到写锁）。
     */
    synchronized Snapshot create() throws IOException, SQLException {
        return snapshot(directory, "manual");
    }

    /**
     * 定时自动备份：仅当距最新 auto 快照超过一天时才新建，并把 auto 快照轮转保留 7 份。
     *
     * <p>每小时被调度一次但一天最多产出一份，是为了在「有可用恢复点」和「不频繁全量复制大库」之间取舍；
     * 该方法只处理 auto- 前缀，manual/upgrade/before-restore 快照由人工或流程产生，不参与自动淘汰。
     *
     * <p>异常策略：IOException/SQLException 只记 warn 不向上抛——定时线程若因单次失败抛出会终止后续调度，
     * 因此宁可跳过这一轮，等下一小时再试。
     */
    private synchronized void automatic() {
        try {
            var copies = list().stream().filter(copy -> copy.name().startsWith("auto-")).toList();
            // list() 已按创建时间倒序，copies.getFirst() 即最新的 auto 快照；为空（首次）或它早于「现在减一天」时才新建，
            // 这样每小时触发也只会在跨过一天时真正复制一次数据库。
            if (copies.isEmpty() || copies.getFirst().createdAt().isBefore(Instant.now().minus(Duration.ofDays(1)))) {
                snapshot(directory, "auto");
                // 新建后重新列举，让后面的淘汰把刚生成的快照一并计入，保证始终按最新 7 份保留。
                copies = list().stream().filter(copy -> copy.name().startsWith("auto-")).toList();
            }
            // 倒序列表跳过前 7 份，其余即「第 8 份及更早」的全部 auto 快照，逐个删除实现保留 7 份的轮转上限；
            // 用 deleteIfExists 使重复执行或文件已被手工删除时依然幂等。
            for (var old : copies.stream().skip(7).toList()) Files.deleteIfExists(directory.resolve("backups").resolve(old.name()));
        } catch (IOException | SQLException exception) {
            // 只告警不重抛：定时任务抛异常会导致 ScheduledExecutorService 取消后续执行，自动备份将永久停摆。
            LoggerFactory.getLogger(DatabaseBackups.class).warn("自动备份失败。", exception);
        }
    }

    /**
     * 生成一份一致性快照：用 VACUUM INTO 把在线主库复制成临时文件，校验通过后原子发布为正式备份。
     *
     * <p>供多条路径复用：MediaDatabase 升级前（upgrade）、LibraryRootChange 换库前/手动（manual）、
     * 本类的 automatic（auto）与 restore 覆盖前（before-restore）；type 决定文件名前缀与后续淘汰归属。
     *
     * @param directory 数据目录，主库与 backups/ 都相对它定位。
     * @param type 文件名前缀，取值 auto/manual/upgrade/before-restore；须与 list() 的正则前缀集合一致，否则生成的备份不会被识别。
     * @return 新发布快照的文件名与创建时间戳。
     * @throws IOException 目录/临时文件创建、校验失败、原子移动或清理失败。
     * @throws SQLException 连接主库或 VACUUM INTO 执行失败。
     */
    static Snapshot snapshot(Path directory, String type) throws IOException, SQLException {
        Path backup = Files.createDirectories(directory.resolve("backups"));
        Instant timestamp = Instant.now();
        // 名字 = 前缀 + 13 位毫秒时间戳 + 8 位随机十六进制串 + .sqlite：时间戳供排序与「距今天数」判断，
        // 随机串避免同一毫秒内两次快照重名；后缀与 list() 的正则共同界定「合法备份」。
        String name = type + "-" + timestamp.toEpochMilli() + "-" + UUID.randomUUID().toString().substring(0, 8) + ".sqlite";
        // 临时文件直接建在 backups/ 内而非系统临时目录，保证后续 ATOMIC_MOVE 与目标同一文件系统/分区，
        // 否则跨分区移动会退化为复制、失去「要么全有要么全无」的原子性；.part 后缀使其不被 list() 收录。
        Path staged = Files.createTempFile(backup, "快照-", ".part");
        try {
            // VACUUM INTO 在一条新连接上把主库当前一致状态重写进目标文件：不同于逐表拷贝，它产出的是紧凑、
            // 无游离页、不含未提交事务的完整数据库副本，且主库在 WAL 模式下仍可在线读写，无需停服。
            try (var db = connect(directory.resolve(DATABASE)); var copy = db.prepareStatement("VACUUM INTO ?")) {
                copy.setString(1, staged.toString());
                copy.execute();
            }
            // 发布前先校验副本的完整性与版本兼容性，坏副本绝不进入 backups/ 正式列表。
            validate(staged);
            // 原子改名是「发布」的唯一动作：此刻之前任何并发的 list()/恢复都看不到半成品；成功后 staged 路径即消失。
            Files.move(staged, backup.resolve(name), StandardCopyOption.ATOMIC_MOVE);
            return new Snapshot(name, timestamp);
        } finally {
            // 无论成功、校验失败还是异常都清理暂存文件：移动成功后它已不存在，deleteIfExists 使其天然幂等。
            Files.deleteIfExists(staged);
        }
    }

    /**
     * 用指定备份替换现有主库，且不启动 Spring 容器（由启动类的 --restore-db 分支直接调用）。
     *
     * <p>流程顺序不可调换：先复制到 .part 并 validate，再取 database.lock 独占锁、对现有库做 before-restore 快照
     * 留出回退点，然后确认没有其它进程在用（WAL 检查点返回 busy=0），最后清理 -wal/-shm 并以原子移动覆盖主库；
     * 任一步失败都不触碰原库。
     *
     * @param directory 数据目录；方法内会重新做绝对路径化与规范化，因此可传相对路径。
     * @param backup 备份文件路径，其内容必须是能被 validate 通过的 SQLite 数据库。
     * @throws IOException 现有库不存在、仍有进程占用、文件复制/移动/-wal 清理失败，或备份校验不通过。
     * @throws SQLException 以普通方式连接现有库执行检查点失败。
     */
    public static void restore(Path directory, Path backup) throws IOException, SQLException {
        directory = directory.toAbsolutePath().normalize();
        Path current = directory.resolve(DATABASE);
        // 恢复针对「已有库」：全新安装没有可覆盖的对象，也无需 before-restore 回退点，直接拒绝以免误建新库。
        if (!Files.isRegularFile(current)) throw new IOException("找不到现有数据库。");
        // 与正常启动共用同一把 database.lock：tryLock 失败说明服务仍在运行，此时覆盖库文件会损坏其连接，
        // 因此提示先结束 VenusStream；FileChannel 与 FileLock 都由 try-with-resources 在退出时释放。
        try (var channel = lockChannel(directory); var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("请先结束 VenusStream。");
            // 先把备份复制到数据目录内的 .part，后续所有校验都针对副本，避免校验期间改动用户提供的原始备份文件。
            Path staged = Files.createTempFile(directory, "恢复-", ".part");
            try {
                Files.copy(backup, staged, StandardCopyOption.REPLACE_EXISTING);
                validate(staged);
                // 覆盖前对当前库做一份 before-restore 快照：一旦恢复的备份不如预期，可用它把库还原到恢复前状态。
                snapshot(directory, "before-restore");
                // 以普通连接执行 wal_checkpoint(TRUNCATE)：第 1 列 busy 为 0 才表示所有 WAL 已归并、无其它连接在用；
                // 非 0 说明仍有读者/写者，必须放弃覆盖，否则残留 -wal 会与新主库混用导致损坏。
                try (var db = connect(current); var statement = db.createStatement();
                     var checkpoint = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                    if (!checkpoint.next() || checkpoint.getInt(1) != 0) throw new IOException("数据库仍在使用。");
                }
                // 检查点已把 WAL 归并进主库，这两个伴随文件不再属于旧库；先删除再换主库，避免新库启动时读到陈旧 WAL。
                Files.deleteIfExists(directory.resolve(DATABASE + "-wal"));
                Files.deleteIfExists(directory.resolve(DATABASE + "-shm"));
                // ATOMIC_MOVE + REPLACE_EXISTING 让「替换主库」成为单个原子操作，读者不会看到中间状态；
                // staged 与 current 同在数据目录内，满足原子移动的同分区前提。
                Files.move(staged, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    /**
     * 打开（必要时创建）数据目录下的 database.lock 文件通道，供调用方 tryLock 获取跨进程独占锁。
     *
     * <p>注意本方法只返回通道、不主动加锁：正常启动由 MediaDatabase.databaseLock Bean 长期持锁，
     * 恢复流程由 restore 临时持锁；锁文件本身只是互斥载体，内容从不写入，进程退出后仍会保留。
     *
     * @param directory 数据目录；若不存在会先递归创建，保证锁文件可落盘。
     * @return 以 CREATE + WRITE 打开的 FileChannel，调用方负责加锁与关闭。
     * @throws IOException 目录创建或锁文件打开失败。
     */
    static FileChannel lockChannel(Path directory) throws IOException {
        Files.createDirectories(directory);
        return FileChannel.open(directory.resolve("database.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    /**
     * 建立到指定 SQLite 文件的普通 JDBC 连接，用于 VACUUM INTO 与 WAL 检查点。
     *
     * <p>刻意不套用 MediaDatabase 里配置了 busy_timeout/外键/WAL 的 DataSource：这里是短命的维护连接，
     * 维护语义不需要业务侧的连接参数，也避免在恢复阶段依赖 Spring 容器。
     *
     * @param database SQLite 文件路径；由调用方保证存在。
     * @return 新的 Connection，由调用方在 try-with-resources 中关闭。
     * @throws SQLException 驱动不可用或无法打开该文件。
     */
    private static Connection connect(Path database) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + database);
    }

    /**
     * 校验一个 SQLite 文件是否是「完整且版本兼容」的 VenusStream 数据库，供发布快照与恢复前使用。
     *
     * <p>四项检查缺一不可：quick_check 验证页结构完整性、foreign_key_check 验证引用关系、
     * user_version 不高于 SCHEMA 保证本程序能打开、sqlite_master 中存在 media 表保证不是任意 SQLite 文件。
     *
     * @param database 待校验的文件（通常是 .part 暂存副本）。
     * @throws SQLException 打开文件或执行 PRAGMA/查询失败。
     * @throws IOException 任一校验不通过时抛出，附带「损坏/记录不完整/版本不受支持/不是 VenusStream 数据库」等原因。
     */
    private static void validate(Path database) throws SQLException, IOException {
        // 用 toUri() 拼出 file: URI，并加 mode=ro&immutable=1：以只读、且假定文件不再变化的方式打开，
        // SQLite 便不会为校验生成 -wal/-shm 或写入任何字节，保证「校验」对备份文件零副作用。
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro&immutable=1");
             var statement = db.createStatement()) {
            // quick_check 返回单行 "ok" 表示结构完整；只要无结果或首行不是 ok 就判定损坏（比全量 integrity_check 更快）。
            try (var check = statement.executeQuery("PRAGMA quick_check")) {
                if (!check.next() || !"ok".equals(check.getString(1))) throw new IOException("备份文件损坏。");
            }
            // foreign_key_check 返回所有违反外键的行；只要有一行就说明媒体记录/进度等引用已不完整，拒绝接受。
            try (var check = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (check.next()) throw new IOException("备份中的媒体记录不完整。");
            }
            // 版本高于 SCHEMA 的备份本程序无法理解；版本低于 SCHEMA 则允许，因为启动时的迁移会把它逐级升上来。
            try (var version = statement.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) > SCHEMA) throw new IOException("备份版本不受支持。");
            }
            // 最后确认存在 media 表，防止把结构碰巧通过前几项检查的其它 SQLite 数据库当成备份恢复进来。
            try (var tables = statement.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='media'")) {
                if (!tables.next() || tables.getInt(1) != 1) throw new IOException("文件不是 VenusStream 数据库。");
            }
        }
    }

    /**
     * 一份已发布备份的描述：文件名与创建时间，供列表展示、按时间排序与轮转淘汰使用。
     *
     * <p>只保留解析自文件名的信息而非 Path，是因为 list()/automatic 都基于 backups/ 下的文件名工作，
     * 轻量的值对象便于流式过滤与排序；它不代表文件一定仍存在（可能已被淘汰删除）。
     *
     * @param name 备份文件名，形如 前缀-13位毫秒时间戳-8位随机串.sqlite；非空，且符合 list() 的命名正则。
     * @param createdAt 从文件名时间戳解析出的创建时刻（Instant，精度毫秒），用于倒序排序与「超过一天」判断。
     */
    record Snapshot(String name, Instant createdAt) {
    }
}
