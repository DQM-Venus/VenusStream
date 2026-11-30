package com.venus.stream.media;

import com.sun.jna.Platform;
import com.sun.nio.file.ExtendedWatchEventModifier;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.FileSystems;
import java.nio.file.LinkOption;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.WatchEvent;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.UUID;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.venus.stream.VenusProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;

/**
 * 媒体库扫描调度服务，负责把磁盘上的媒体文件与数据库索引保持同步。
 * 处于整体架构的调度层：通过 VenusProperties 读取媒体根目录，借助 LibraryFiles
 * 校验路径、MediaProbe（FFprobe）探测元数据，并把结果写入 MediaIndex 与 FolderIndex。
 * 并发模型为「单扫描任务 + 单监听线程」：worker 是单线程执行器，保证同一时刻只有
 * 一个扫描任务写索引；observer 单线程负责 WatchService 事件与定时兜底；二者用
 * synchronized 保护 current 状态与 pending 变更集合，避免并发写 SQLite。
 * 之所以复用同一个单任务并用状态机（idle/running/complete/failed）管理，是为了
 * 合并短时间内的批量文件变更、减少重复的 FFprobe 探测，并确保只有一轮完整扫描
 * 成功之后才标记缺失条目，从而在目录临时不可读时保留旧索引，避免误伤收藏与进度。
 */
@Service
class LibraryScan {

    /** 扫描日志，记录完成统计、失败原因与目录监听降级信息。 */
    private static final Logger LOG = LoggerFactory.getLogger(LibraryScan.class);

    /** 全局配置：提供媒体根目录与示例模式；mediaRoot 为 null 时服务进入未配置状态。 */
    private final VenusProperties properties;
    /** 路径与 MIME 校验组件，负责解析媒体根目录并判断扩展名是否受支持。 */
    private final LibraryFiles files;
    /** 媒体索引读写组件，保存探测结果、标记可见与缺失、执行文件身份重关联。 */
    private final MediaIndex index;
    /** FFprobe 元数据探测组件，仅对视频类文件调用以读取时长、编码等参数。 */
    private final MediaProbe probe;
    /** 目录树索引组件，扫描时记录文件夹并在完整扫描后标记缺失目录。 */
    private final FolderIndex folders;
    /** 单线程扫描执行器：串行执行扫描任务，保证任意时刻只有一个任务写索引。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    /** 单线程监听执行器：运行 WatchService 事件循环或降级后的定时全量校对。 */
    private final ExecutorService observer = Executors.newSingleThreadExecutor();
    /** WatchService 实例，监听媒体根目录变更；创建失败时降级为定时扫描。 */
    private volatile WatchService watcher;
    /** 根目录的监听键；Windows 下用单个 FILE_TREE 句柄覆盖整棵目录树，需单独保存以便取消或续订。 */
    private volatile WatchKey rootWatch;
    /** 去抖期间收集的变更路径（LinkedHashSet 去重且保持插入顺序），静默期结束后一次性提交。 */
    private final Set<Path> pending = new LinkedHashSet<>();
    /** 是否需执行一次全量扫描；由事件溢出、根目录上下线、定时兜底或失败重试置位。 */
    private boolean fullPending;
    /** 当前扫描状态（状态机）；volatile 保证 observer 与 worker 之间可见，写操作在 synchronized 内进行。 */
    private volatile ScanStatus current = new ScanStatus("idle", null, null, null, 0, 0, 0, null);

    /**
     * 构造扫描调度器，注入全部协作组件并设置初始状态。
     * 未配置媒体根目录时直接置为 unconfigured，避免后续启动无意义的空扫描。
     * @param properties 全局配置，提供媒体根目录与示例模式开关
     * @param files 路径与 MIME 校验组件
     * @param index 媒体索引读写组件
     * @param probe FFprobe 元数据探测组件
     * @param folders 目录树索引组件
     */
    LibraryScan(VenusProperties properties, LibraryFiles files, MediaIndex index, MediaProbe probe, FolderIndex folders) {
        this.properties = properties;
        this.files = files;
        this.index = index;
        this.probe = probe;
        this.folders = folders;
        if (properties.mediaRoot() == null) {
            current = new ScanStatus("unconfigured", null, null, null, 0, 0, 0, "请在服务端配置视频目录。");
        }
    }

    /**
     * 应用就绪后启动一次扫描并注册目录监听（由 Spring ApplicationReadyEvent 触发）。
     * 非示例模式且配置了根目录时，优先创建 WatchService 交给 observer 线程做事件驱动扫描；
     * 若创建监听失败则降级为 periodic 定时全量校对，最后总会调用 start() 做一次启动扫描。
     * 示例模式下不访问真实磁盘，故整体跳过。
     */
    @EventListener(ApplicationReadyEvent.class)
    void scanAtStartup() {
        if (!properties.sampleMode()) {
            if (properties.mediaRoot() != null) {
                try {
                    watcher = FileSystems.getDefault().newWatchService();
                    observer.execute(this::observe);
                } catch (IOException exception) {
                    LOG.warn("无法监听目录，自动执行定期校对。", exception);
                    observer.execute(this::periodic);
                }
            }
            start();
        }
    }

    /**
     * 请求一次扫描并返回当前状态；已在运行或未配置时直接返回现有状态，不重复排队。
     * 传空变更列表表示全量扫描；并发调用由 synchronized 保证只产生一个 running 任务。
     * @return 当前 ScanStatus，running/unconfigured 时原样返回，否则返回新排队的 running 状态
     */
    synchronized ScanStatus start() {
        if (current.state().equals("running") || current.state().equals("unconfigured")) {
            return current;
        }
        return queue(List.of());
    }

    /**
     * 内部排队：生成带唯一 id 的 running 状态并提交给单线程 worker 执行。
     * 复用同一个 worker 而非每事件新建线程，使批量变更合并为一次扫描并串行写索引。
     * @param changes 需要扫描的路径；空列表代表从根目录全量遍历
     * @return 新建并已提交执行的 running 状态
     */
    private ScanStatus queue(List<Path> changes) {
        ScanStatus started = new ScanStatus("running", UUID.randomUUID().toString(),
                Instant.now(), null, 0, 0, 0, null);
        current = started;
        worker.execute(() -> scan(started, changes));
        return started;
    }

    /**
     * 返回当前扫描状态快照，供状态查询接口读取。
     * @return 当前 ScanStatus（可能为 idle/running/complete/failed/unconfigured）
     */
    ScanStatus current() {
        return current;
    }

    /**
     * 应用关闭时释放资源：中断 observer/worker 线程并关闭 WatchService。
     * 关闭监听失败只记 debug 日志，不阻止退出流程。
     */
    @PreDestroy
    void stop() {
        observer.shutdownNow();
        if (watcher != null) {
            try { watcher.close(); } catch (IOException exception) { LOG.debug("关闭目录监听失败。", exception); }
        }
        worker.shutdownNow();
    }

    /**
     * WatchService 事件循环（observer 线程）：收集变更、去抖，并在必要时触发扫描。
     * 每 1 秒轮询一次事件；事件溢出、根目录上下线、距上次超过 24 小时或上一轮失败后
     * 15 秒都会置 fullPending 触发兜底全量扫描，以弥补 WatchService 可能丢失事件的问题。
     * 只有变更静默满 2 秒且当前无 running 任务时才排队，避免频繁重启扫描。
     * 遇 ClosedWatchServiceException 视为服务退出，正常结束循环。
     */
    private void observe() {
        long lastEvent = 0;
        // 24 小时兜底：即便事件监听正常，也定期做一次全量扫描，纠正可能漏掉的事件。
        // 用纳秒计时避免受系统时钟调整影响；retryAt 控制 failed 状态后的重试间隔。
        long fullAt = System.nanoTime() + TimeUnit.DAYS.toNanos(1);
        long retryAt = 0;
        // 记录根目录初始在线状态，用于检测目录被卸载或重新挂载。
        boolean online = Files.isDirectory(properties.mediaRoot());
        try {
            while (!Thread.currentThread().isInterrupted()) {
        // 每 1 秒轮询一次，既及时响应事件又能在无事件时执行下面的定时与去抖检查。
                WatchKey key = watcher.poll(1, TimeUnit.SECONDS);
                if (key != null) {
                    lastEvent = System.nanoTime();
                    Path directory = (Path) key.watchable();
                    for (var event : key.pollEvents()) {
        // OVERFLOW 表示事件队列溢出、已有变更丢失，只能靠一次全量扫描兜底。
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) fullPending = true;
        // 忽略落在 .venusstream-work 工作目录下的事件，避免扫描上传/缓存临时文件。
                        else if (event.context() instanceof Path name && watchablePath(name)) {
                            Path changed = directory.resolve(name);
        // 对修改事件只关心受支持的媒体类型；创建/删除事件一律纳入待扫描集合。
                            if (event.kind() != StandardWatchEventKinds.ENTRY_MODIFY || LibraryFiles.mimeType(changed) != null) {
                                pending.add(changed);
                            }
                        }
                    }
        // 监听键失效（目录被删除或移走）时，把该目录本身加入待扫描以便标记缺失。
                    if (!key.reset()) pending.add(directory);
                }
                long now = System.nanoTime();
        // 检测根目录在线状态翻转：上线/离线都需全量重扫；离线时取消根监听键，
        // 让扫描期间目录临时不可读也能保留旧索引，待恢复后再重新注册。
                boolean present = Files.isDirectory(properties.mediaRoot());
                if (present != online) {
                    online = present;
                    fullPending = true;
                    if (!online && rootWatch != null) rootWatch.cancel();
                }
        // 到达 24 小时兜底点，或上一轮失败且已过 15 秒重试间隔，均触发全量扫描；
        // 同时把兜底点顺延一天、重试点顺延 15 秒，避免同一时刻反复排队。
                if (now >= fullAt || ("failed".equals(current.state()) && now >= retryAt)) {
                    fullPending = true;
                    fullAt = now + TimeUnit.DAYS.toNanos(1);
                    retryAt = now + TimeUnit.SECONDS.toNanos(15);
                }
        // 变更静默满 2 秒（去抖）或需全量扫描时才触发，合并连续写入造成的批量事件。
                if (fullPending || (!pending.isEmpty() && now - lastEvent >= TimeUnit.SECONDS.toNanos(2))) {
        // 与 worker 串行：仅当没有 running 任务时才排队，并把本轮收集的变更一次性提交后清空。
                    synchronized (this) {
                        if (!"running".equals(current.state())) {
                            queue(fullPending ? List.of() : List.copyOf(pending));
                            pending.clear();
                            fullPending = false;
                        }
                    }
                }
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        // watcher 被 stop() 关闭时 poll 会抛此异常：空 catch 即表示服务正在退出，属预期终止。
        } catch (java.nio.file.ClosedWatchServiceException exception) {
            // 服务正在退出。
        }
    }

    /**
     * 判断事件路径是否应被处理：路径中任一段等于 .venusstream-work 工作目录名时返回 false。
     * 工作目录存放上传临时文件、票据与「旧索引」等内部数据，其内容变化不应触发媒体扫描。
     * @param path WatchService 给出的相对路径
     * @return true 表示应纳入扫描，false 表示属于工作目录需跳过
     */
    private static boolean watchablePath(Path path) {
        // 逐段比较并忽略大小写，覆盖工作目录出现在路径任意层级的情况。
        for (Path part : path) if (part.toString().equalsIgnoreCase(StorageService.WORK_DIR)) return false;
        return true;
    }

    /**
     * 为目录注册 WatchService 监听。
     * Windows 下只对根目录注册一次并使用 FILE_TREE 扩展修饰符递归监听整棵目录树，
     * 这样用户改名或移动子目录时不会因句柄失效而丢失事件；非 Windows 则逐目录注册。
     * @param root 媒体根目录，用于判断是否只注册根句柄
     * @param directory 当前遍历到的目录
     * @throws IOException 注册监听失败时抛出，由上层扫描的异常处理降级
     */
    private void watchDirectory(Path root, Path directory) throws IOException {
        if (watcher == null) return;
        WatchEvent.Kind<?>[] events = { StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY };
        // Windows 用单个根句柄 + FILE_TREE 递归监听；其余平台只能为每个目录分别注册。
        if (Platform.isWindows()) {
            // 仅打开根目录的监听句柄，允许用户在 Windows 中改名或移动子目录。
            if (directory.equals(root) && (rootWatch == null || !rootWatch.isValid() || !root.equals(rootWatch.watchable()))) {
                if (rootWatch != null) rootWatch.cancel();
        // FILE_TREE 让一个根目录句柄覆盖所有子目录的增删改事件；
        // 仅当根句柄不存在、已失效或指向别的目录时才重新注册，避免重复占用句柄。
                rootWatch = root.register(watcher, events, ExtendedWatchEventModifier.FILE_TREE);
            }
        // 非 Windows 无递归修饰符，遍历时对遇到的每个目录分别注册监听。
        } else directory.register(watcher, events);
    }

    /**
     * 降级后的定时校对循环：WatchService 创建失败时改为每 24 小时触发一次全量扫描。
     * 与 observe 的 24 小时兜底目的相同——在无法依赖文件系统事件时仍能定期修正索引。
     * 线程被中断（应用退出）时恢复中断标志并结束循环。
     */
    private void periodic() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
        // 每天一次全量扫描，是事件监听不可用时的最低限度的索引一致性保证。
                TimeUnit.DAYS.sleep(1);
                start();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 执行一轮扫描：遍历文件树探测并写入索引，最后按扫描结果标记缺失条目。
     * 全量扫描（changes 为空）从根目录递归遍历；增量扫描只遍历给定的变更路径。
     * 只有完整遍历成功、且再次确认根目录可读后，才在 synchronized 内提交 missing 标记与
     * complete 状态；任何 IO/运行时异常都会把状态置为 failed 且不做缺失标记，从而保留旧索引。
     * @param started 本轮扫描的 running 状态（含唯一 id）
     * @param changes 需扫描的路径列表，空表示全量
     */
    private void scan(ScanStatus started, List<Path> changes) {
        ScanCounts counts = new ScanCounts();
        try {
            Path root = files.root();
        // 遍历器负责登记目录、注册监听并逐个探测受支持的媒体文件。
            var visitor = new SimpleFileVisitor<Path>() {
            /**
             * 进入目录前：跳过工作目录与符号链接目录，登记目录并注册监听。
             * @return SKIP_SUBTREE 表示跳过该子树，CONTINUE 表示继续遍历
             */
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
            // 跳过 .venusstream-work 工作目录（内部临时文件）以及 toRealPath 不一致的
            // 符号链接目录，防止遍历逃逸出媒体库或把内部数据写进索引。
                    if ((!directory.equals(root) && directory.getFileName().toString().equalsIgnoreCase(StorageService.WORK_DIR))
                            || !directory.equals(directory.toRealPath())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
            // 以本轮 scanId 登记目录，供扫描结束后按未出现者标记缺失。
                    folders.remember(root.relativize(directory).toString(), attrs.lastModifiedTime().toMillis(), started.id());
                    watchDirectory(root, directory);
                    return FileVisitResult.CONTINUE;
                }

            /**
             * 访问文件时：仅对普通且受支持的媒体文件做探测，并容错处理文件被移走的情况。
             * @return 始终 CONTINUE，单个文件失败不影响整棵文件树遍历
             */
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
            // 应用退出时中断扫描，抛出 IOException 让本轮以 failed 收尾而不误标缺失。
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("扫描已停止。");
                    }
            // 只处理普通文件且扩展名受支持者；目录、其他类型与符号链接目标留待相应分支。
                    if (attrs.isRegularFile() && LibraryFiles.mimeType(file) != null) {
                        try {
            // toRealPath 校验排除符号链接，isReadable 排除无权限项；不可读时不探测也不写失败索引。
                            if (file.equals(file.toRealPath()) && Files.isReadable(file)) {
                                inspect(root, file, root.relativize(file).toString(), attrs, started.id(), counts);
                            }
            // 文件在遍历期间被移走：空 catch 属预期行为，扫描继续，缺失在本轮末尾统一标记。
                        } catch (NoSuchFileException exception) {
                            // 文件被移走时，扫描继续并在本轮结束后更新索引。
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            };
        // 空变更列表 = 全量遍历根目录；否则只遍历变更涉及的各路径。
            if (changes.isEmpty()) Files.walkFileTree(root, visitor);
        // 增量模式：逐个变更路径遍历，越界路径已在下方用 startsWith 过滤。
            else for (Path changed : changes) {
        // 丢弃不在根目录下的路径，防止事件携带的越界路径被扫描。
                if (!changed.startsWith(root)) continue;
                try {
                    Files.walkFileTree(changed, visitor);
        // 变更路径已被删除：空 catch 属预期行为，缺失条目在本轮末尾标记。
                } catch (NoSuchFileException exception) {
                    // 删除后的路径在本轮结束时标记。
                }
            }
        // 提交结果前再次解析根目录：若目录此刻不可读会抛 IOException 走 catch，
        // 本轮以 failed 结束且不标记缺失，从而保留旧索引（目录临时不可读的降级策略）。
            files.root();
            int missing = 0;
        // 与 start/observe 串行：在同一临界区内提交缺失标记与最终状态，避免状态与索引不一致。
            synchronized (this) {
        // 只有全量扫描（或根目录本身变更）才允许整库标记缺失；增量扫描若整库比对
        // 会把尚未遍历到的文件误判为丢失，故此处按范围区分整库与局部标记。
                if (changes.isEmpty() || changes.contains(root)) {
                    missing = index.markMissing(started.id());
                    folders.markMissing(started.id());
        // 增量模式只针对变更路径及其子树做局部缺失标记，避免影响其余索引。
                } else for (Path changed : changes) {
                    if (!changed.startsWith(root)) continue;
                    String relative = root.relativize(changed).toString();
                    index.markMissingUnder(relative, started.id());
                    folders.markMissingUnder(relative, started.id());
                }
        // 仅遍历无异常才到达这里：置 complete 并记录统计与缺失数量。
                current = started.finish("complete", counts, missing, null);
            }
        // 成功日志汇总本轮检查数、探测失败数与移出媒体库的缺失数。
            LOG.info("扫描完成。已检查 {} 个文件，{} 个读取参数失败，{} 个文件已移出媒体库。",
                    counts.files, counts.failures, missing);
        // 任何 IO/运行时异常（含根目录不可读、扫描被中断）都视为本轮未完成：
        // 置 failed 且 missing 记 0，不改动 available，保留旧索引等待下一轮重试。
        } catch (IOException | RuntimeException exception) {
        // 失败状态会被 observe 的 15 秒重试分支捕获，自动再次排队全量扫描。
            current = started.finish("failed", counts, 0, "扫描未完成。请检查视频目录是否可读后重试。");
            LOG.warn("扫描未完成。", exception);
        }
    }

    /**
     * 登记单个文件夹（供上传/新建目录等外部调用即时维护目录树）。
     * 若当前有 running 扫描则沿用其 scanId，否则用固定标记 created，避免被误判为缺失。
     * @param relative 相对根目录的路径
     * @param modifiedAt 目录最后修改时间（毫秒）
     */
    synchronized void registerFolder(String relative, long modifiedAt) {
        folders.remember(relative, modifiedAt, current.state().equals("running") ? current.id() : "created");
    }

    /**
     * 发布一个已完成上传/生成的文件：读取其属性、文件身份并立即写入媒体索引。
     * 复用当前 running 扫描的 id（否则用 uploaded），使新条目不会被随后一轮扫描误标缺失。
     * @param file 磁盘上的实际文件路径
     * @param relative 相对根目录的路径
     * @param metadata 已探测的元数据，可为 null
     * @throws IOException 读取文件属性或文件身份失败时抛出
     */
    synchronized void registerPublished(Path file, String relative, MediaMetadata metadata) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        index.save(relative, attrs.size(), attrs.lastModifiedTime().toMillis(), metadata,
                current.state().equals("running") ? current.id() : "uploaded", FileIdentity.read(file, attrs));
    }

    /**
     * 检查单个文件并按需更新索引：先登记文件身份，命中缓存则只标记已见，否则探测并保存。
     * 探测前后各读一次文件属性，若大小或修改时间发生变化则放弃本轮写入、留到下一轮，
     * 避免把探测过程中被改写的文件以旧参数固化进索引。
     * @param root 媒体根目录
     * @param file 实际文件路径
     * @param relative 相对根目录路径
     * @param attrs 遍历时取得的文件属性（作为探测前基线）
     * @param scanId 本轮扫描 id
     * @param counts 本轮统计计数器
     * @throws IOException 读取属性、探测被中断或写索引失败时抛出
     */
    private void inspect(Path root, Path file, String relative, BasicFileAttributes attrs, String scanId, ScanCounts counts)
            throws IOException {
        // 计入本轮已检查文件数，无论最终是否复用了已有元数据。
        counts.files++;
        long modifiedAt = attrs.lastModifiedTime().toMillis();
        // 读取 Windows 文件身份（跨卷/非 Windows 为 null），用于改名/移动后的重关联。
        String identity = FileIdentity.read(file, attrs);
        // 先尝试凭文件身份把旧索引条目重定位到当前路径，再决定是否复用元数据。
        index.identify(root, relative, identity);
        // 复用条件：相对路径、大小、修改时间都未变且探测状态为 ready（且探测修订号一致）；
        // 命中则无需再次调用 FFprobe，仅标记本轮已见即可。
        if (index.hasCurrentMetadata(relative, attrs.size(), modifiedAt)) {
            index.markSeen(relative, scanId);
            return;
        }
        // 图片/压缩包/文本无需 FFprobe 探测，只有音视频类才进入下面的探测分支。
        boolean readable = LibraryFiles.readable(LibraryFiles.extension(file));
        MediaMetadata metadata = null;
        try {
        // 仅对非可直接读取的音视频文件调用 FFprobe；探测失败只记日志，保留 metadata=null。
            if (!readable) metadata = probe.read(file);
        // 探测或元数据解析失败：降级为失败条目继续扫描，不中断整轮任务。
        } catch (IOException | JacksonException exception) {
            LOG.warn("无法读取视频参数。文件为 {}，原因是 {}", relative, exception.getMessage());
        // 探测被中断：恢复中断标志并抛出 IOException，让本轮以 failed 收尾。
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("扫描已停止。", exception);
        }
        // 探测结束后重读属性，与遍历时的基线比较，判断文件在探测期间是否被改写。
        BasicFileAttributes latest = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        // 大小或修改时间已变化：本轮不写入，仅标记已见，把该文件留到下一轮重新探测，
        // 以免把探测过程中间态的参数固化进索引。
        if (attrs.size() != latest.size() || !attrs.lastModifiedTime().equals(latest.lastModifiedTime())) {
            index.markSeen(relative, scanId);
            return;
        }
        // 需要探测却未得到元数据（探测失败）：计入失败数，索引仍会保存为 failed 状态。
        if (metadata == null && !readable) {
            counts.failures++;
        }
        // 保存/更新媒体索引：写入大小、修改时间、元数据、扫描 id 与文件身份。
        index.save(relative, attrs.size(), modifiedAt, metadata, scanId, identity);
    }

    /**
     * 一次扫描任务的状态快照（不可变记录）。
     * state 取值 idle/unconfigured/running/complete/failed；id 为 running 任务生成，
     * 用于把索引条目的 last_seen_scan 与所属轮次对应起来。
     * files/failures/missing 为完成后的统计，message 携带面向用户的提示或失败原因。
     */
    record ScanStatus(String state, String id, Instant startedAt, Instant finishedAt,
                      int files, int failures, int missing, String message) {

        /**
         * 由 running 状态派生出终态：保留 id 与开始时间，填入完成时间、统计与提示。
         * @param state 终态（complete 或 failed）
         * @param counts 本轮统计
         * @param missing 本轮标记的缺失数
         * @param message 面向用户的提示，可为 null
         * @return 新的终态 ScanStatus
         */
        private ScanStatus finish(String state, ScanCounts counts, int missing, String message) {
            return new ScanStatus(state, id, startedAt, Instant.now(), counts.files, counts.failures, missing, message);
        }
    }

    /**
     * 单轮扫描的可变计数器，仅在 worker 单线程内累加，无需额外同步。
     * files 为已检查文件数，failures 为需探测却未得到元数据的失败数。
     */
    private static class ScanCounts {
        private int files;
        private int failures;
    }
}
