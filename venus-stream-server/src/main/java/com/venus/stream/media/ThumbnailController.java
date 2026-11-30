package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.venus.stream.VenusProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * 视频缩略图控制器：按同名本地封面、视频内嵌封面流、FFmpeg 抽帧三级回退产出预览图。
 * 处于控制器层，向下依赖 MediaIndex（判定视频与元数据）、LibraryFiles（解析磁盘路径）与
 * VenusProperties（ffmpeg 路径、数据目录）；成品落在数据目录的 thumbnails 子目录，按媒体 id 与
 * 内容摘要命名，源文件变化即自动失效，避免陈旧缓存。
 * 设计取舍：缩略图生成昂贵且依赖外部 FFmpeg，故用单线程 worker 加有界队列（48）串行抽帧，
 * 以 pending 去重同一目标、failures 记录 5 分钟失败冷却；队列满返回 503，其余未完成请求统一
 * 返回 202 并带 Retry-After，约定客户端轮询，直到命中缓存返回 200 或 missing 返回 404。
 * 并发：pending 与 failures 皆为并发容器，保证多请求下不重复入队；图片响应为 private 短缓存（1 分钟）。
 * 抽取以临时文件加原子移动落盘，FFmpeg 子进程设 30 秒超时并强制销毁，防止慢文件拖垮整个服务。
 */
@RestController
class ThumbnailController {

    /** 本地同名封面允许的图片扩展名；按 jpg、jpeg、png、webp 顺序探测，webp 一并纳入以支持现代封面。 */
    private static final List<String> EXTENSIONS = List.of("jpg", "jpeg", "png", "webp");
    /** 缩略图生成日志，仅记录失败，避免高频请求刷屏。 */
    private static final Logger LOG = LoggerFactory.getLogger(ThumbnailController.class);
    /** 本地封面体积上限 12 MiB（12L 左移 20 位），过滤误命名的大文件，防止把整图读进内存或误当封面。 */
    private static final long MAX_LOCAL_ART = 12L << 20;

    /** 抽帧线程池：核心与最大线程均为 1，配合容量 48 的 ArrayBlockingQueue 串行执行，避免多进程并发抢 CPU；
     *  空闲不保活、队列有界，拒绝时由 enqueue 转 503，属可控背压而非无界堆积。 */
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(48));
    /** 正在生成的目标集合，add 成功才入队，保证同一缩略图同时只有一个抽帧任务。 */
    private final Set<Path> pending = ConcurrentHashMap.newKeySet();
    /** 生成失败目标及其冷却到期时间戳（毫秒），到期前直接返回 missing，避免反复触发耗时的 FFmpeg。 */
    private final ConcurrentHashMap<Path, Long> failures = new ConcurrentHashMap<>();
    /** 媒体索引，用于确认 id 为视频并读取时长、内嵌封面流序号等元数据。 */
    private final MediaIndex media;
    /** 磁盘文件解析，把媒体 id 对应的相对路径解析为实际文件。 */
    private final LibraryFiles files;
    /** 应用配置，提供 ffmpeg 可执行文件与数据目录位置。 */
    private final VenusProperties properties;
    /** 缩略图缓存目录：数据目录下的 thumbnails，构造时确保存在；临时文件与成品都写在此处以便原子移动。 */
    private final Path cache;

    /**
     * 由 Spring 构造注入协作者，并在数据目录下创建 thumbnails 缓存目录。
     *
     * @param media 媒体索引，判定视频类型与读取元数据
     * @param files 磁盘文件解析器
     * @param properties 应用配置，提供 ffmpeg 路径与数据目录
     * @throws IOException 缓存目录无法创建时由 Spring 抛出，Bean 初始化失败
     */
    ThumbnailController(MediaIndex media, LibraryFiles files, VenusProperties properties)
            throws IOException {
        this.media = media;
        this.files = files;
        this.properties = properties;
        this.cache = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize().resolve("thumbnails"));
    }

    /**
     * 视频缩略图端点，实现三级回退：同名本地封面、内嵌封面流、FFmpeg 按时间点抽帧。
     * HTTP：GET /api/media/{id}/thumbnail，命中缓存或本地封面返回 200（private 缓存 1 分钟），
     * 首次触发异步生成返回 202 并带 Retry-After: 2 供轮询，生成失败、非视频或媒体不存在返回 404，
     * 队列满返回 503；命中缓存后为纯读幂等，首次请求可能触发一次生成。
     * 鉴权：方法内未显式校验，依赖全局登录主体。
     *
     * @param id 视频媒体 id
     * @return 图片响应、202 轮询响应或 404
     */
    @GetMapping("/api/media/{id}/thumbnail")
    ResponseEntity<?> media(@PathVariable String id) {
        var item = media.find(id);
        if (item.isEmpty() || !item.get().kind().equals("video")) {
            return missing();
        }
        try {
            var file = files.find(media.findPath(id).orElseThrow()).orElseThrow(IOException::new);
            Path path = file.path();
            String filename = path.getFileName().toString();
            String title = filename.substring(0, filename.lastIndexOf('.'));
            // 第一级：优先用同目录下与影片同名的封面（含 -thumb 与 -poster），命中即直接返回，零外部进程开销。
            Optional<Path> art = findArt(path.getParent(), List.of(title, title + "-thumb", title + "-poster"));
            if (art.isPresent()) {
                return image(art.get());
            }
            var metadata = item.get().metadata();
            Integer cover = metadata == null ? null : metadata.videoCoverStreamIndex();
            // 版本摘要纳入路径、大小、修改时间、封面流与算法版本 2：任一变化都会改变文件名，
            // 使旧缓存自然失效并被 generate 清理，避免源片替换后仍显示旧图。
            String version = digest(path + "|" + file.size() + "|" + Files.getLastModifiedTime(path) + "|2|" + cover);
            Path target = cache.resolve(id + "-" + version + ".jpg");
            Double duration = metadata == null ? null : metadata.durationSeconds();
            // 抽帧时间点取片长的 10% 且封顶 30 秒：靠前的画面通常更具代表性，又能避开纯黑片头；
            // 无时长信息时退化为固定第 3 秒。
            double seek = duration == null ? 3 : Math.min(duration * .10, 30);
            // 第二、三级交给 enqueue 异步执行：先抽内嵌封面流，再按 seek 抽视频帧，
            // 失败则回退第 2 秒、第 0 秒，逐级兜底以提高成功率。
            return enqueue(target, id, part -> (cover != null && render(path, part, 0, "0:" + cover, "480:270"))
                    || render(path, part, seek, "0:V:0", "480:270")
                    || (seek > 2 && render(path, part, 2, "0:V:0", "480:270"))
                    || render(path, part, 0, "0:V:0", "480:270"));
        } catch (IOException | java.util.NoSuchElementException exception) {
            // 路径解析失败、文件不可读或元数据缺失都按无缩略图处理，返回 404 而非 500。
            return missing();
        }
    }

    /**
     * 缩略图缓存未命中时的统一入口：命中成品直接返回，否则去重入队并返回轮询或背压响应。
     * 契约：已存在成品返回 200；首次请求返回 202 且 Retry-After: 2，客户端据此轮询；
     * 近期失败目标返回 404（冷却期内不再重试）；队列满被拒绝返回 503 且 Retry-After: 5。
     *
     * @param target 期望产出的缓存文件路径
     * @param prefix 清理旧缓存用的文件名前缀（媒体 id）
     * @param renderer 真正执行抽帧的回调，含多级回退
     * @return 200 图片、202 轮询、404 冷却或失败、503 背压响应
     */
    private ResponseEntity<?> enqueue(Path target, String prefix, Renderer renderer) {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return image(target);
        }
        long now = System.currentTimeMillis();
        // 先清理已过期的失败记录：冷却以绝对时间戳存放，过期后允许下次请求重新尝试抽帧。
        failures.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (failures.containsKey(target)) return missing();
        // pending.add 是原子去重：仅首个请求把同一目标放入队列，后续请求直接拿到 202，不重复生成。
        if (pending.add(target)) {
            try {
                worker.execute(() -> generate(target, prefix, renderer));
            } catch (RejectedExecutionException exception) {
                // 有界队列（48）已满：撤回 pending 标记，返回 503 并给较长 Retry-After，让客户端稍后再来。
                pending.remove(target);
                return waitFor(HttpStatus.SERVICE_UNAVAILABLE, "5");
            }
        }
        // 已在生成中或刚入队：统一 202 加 Retry-After: 2，约定客户端短间隔轮询直到成品出现。
        return waitFor(HttpStatus.ACCEPTED, "2");
    }

    /**
     * 在与影片同目录下按候选名与 EXTENSIONS 组合探测本地封面文件（第一级回退）。
     *
     * @param directory 影片所在目录
     * @param names 候选基础名（同名、-thumb、-poster），按优先级排列
     * @return 第一个通过校验的封面路径，未找到返回 empty
     * @throws IOException 读取候选文件属性或魔数失败时抛出，由调用方统一转 404
     */
    private Optional<Path> findArt(Path directory, List<String> names) throws IOException {
        for (String name : names) {
            for (String extension : EXTENSIONS) {
                Path candidate = directory.resolve(name + "." + extension);
                // 校验四重：是普通文件（NOFOLLOW_LINKS 不跟随符号链接，防越出媒体库）、
                // 与 realPath 一致（排除软链指向库外）、非空且不超过 MAX_LOCAL_ART、魔数与扩展名相符。
                if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                        && candidate.equals(candidate.toRealPath())
                        && Files.size(candidate) > 0 && Files.size(candidate) <= MAX_LOCAL_ART && matchesImage(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 读取文件头 12 字节校验魔数，确认候选确实是图片而非同名误放的文本或占位文件。
     *
     * @param image 待校验的候选文件路径
     * @return 魔数与扩展名匹配且长度足够时返回 true
     * @throws IOException 打开文件失败时抛出
     */
    private boolean matchesImage(Path image) throws IOException {
        try (var input = Files.newInputStream(image)) {
            // 取前 12 字节即可覆盖 PNG 的 8 字节签名与 WebP 的 RIFF 加 WEBP 签名，无需读整图。
            byte[] prefix = input.readNBytes(12);
            String name = image.getFileName().toString().toLowerCase(Locale.ROOT);
            if (prefix.length < 12) {
                return false;
            }
            if (name.endsWith(".png")) {
                return prefix[0] == (byte) 0x89 && prefix[1] == 'P' && prefix[2] == 'N' && prefix[3] == 'G';
            }
            // WebP 以 RIFF 开头、第 8 字节起为 WEBP；单独识别以正确返回 image/webp 内容类型。
            if (name.endsWith(".webp")) {
                return prefix[0] == 'R' && prefix[1] == 'I' && prefix[2] == 'F' && prefix[3] == 'F'
                        && prefix[8] == 'W' && prefix[9] == 'E' && prefix[10] == 'B' && prefix[11] == 'P';
            }
            // 其余按 JPEG 处理（0xFFD8FF 起始），涵盖 jpg 与 jpeg。
            return prefix[0] == (byte) 0xff && prefix[1] == (byte) 0xd8 && prefix[2] == (byte) 0xff;
        }
    }

    /**
     * 后台线程执行抽帧并落盘：写临时文件、原子移动到目标、清理同前缀旧缓存。
     * 失败时记录 5 分钟冷却，finally 中无论成败都清理临时文件并移除 pending 标记。
     *
     * @param target 目标缓存文件
     * @param prefix 旧缓存清理前缀
     * @param renderer 抽帧回调，含内嵌封面与多级时间点回退
     */
    private void generate(Path target, String prefix, Renderer renderer) {
        Path part = null;
        try {
            // 先写同目录临时文件，成功后再原子移动：客户端只会看到完整文件，不会读到写一半的图。
            part = Files.createTempFile(cache, "extract-", ".jpg");
            if (!renderer.render(part)) {
                throw new IOException("无法生成缩略图。");
            }
            // ATOMIC_MOVE 加 REPLACE_EXISTING 保证成品一次出现；同目录内的移动通常可原子完成。
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            // 版本摘要变化会留下旧前缀文件，逐一删除只保留本次 target，避免缓存目录无限膨胀。
            try (var entries = Files.newDirectoryStream(cache, prefix + "-*.jpg")) {
                for (Path obsolete : entries) {
                    if (!obsolete.equals(target)) {
                        Files.deleteIfExists(obsolete);
                    }
                }
            }
        } catch (IOException exception) {
            // 抽帧或落盘失败：记一条 5 分钟冷却，期间该目标直接返回 404，防止反复触发昂贵的 FFmpeg。
            LOG.warn("影片 {} 的缩略图生成失败：{}", prefix, exception.getMessage());
            failures.put(target, System.currentTimeMillis() + Duration.ofMinutes(5).toMillis());
        } catch (InterruptedException exception) {
            // 等待 FFmpeg 被中断：恢复中断标志，让线程保持可取消状态，冷却与清理交给 finally。
            Thread.currentThread().interrupt();
        } finally {
            if (part != null) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException ignored) {
                    // 临时文件删除失败不影响成品，留待后续 generate 的旧缓存清理再兜底，故此处刻意吞掉。
                    // 缓存临时文件会在后续处理时再尝试清理。
                }
            }
            // 无论成功、失败还是被拒绝，都必须释放 pending，否则该目标将永远返回 202 再无人生成。
            pending.remove(target);
        }
    }

    /**
     * 调用 FFmpeg 抽取单帧到临时文件，是第三级回退的实际执行体。
     *
     * @param source 源视频路径
     * @param part 输出临时文件
     * @param seek 定位秒数，大于 0 时加 -ss 快进；0 表示从片头开始
     * @param stream -map 选择的流（内嵌封面如 "0:2" 或视频流 "0:V:0"）
     * @param dimensions 缩放目标（如 480:270），按等比缩小并对齐偶数边
     * @return ffmpeg 在 30 秒内正常退出且产出非空文件时返回 true
     * @throws IOException 启动进程或读取输出失败时抛出
     * @throws InterruptedException 等待进程被中断时抛出
     */
    private boolean render(Path source, Path part, double seek, String stream, String dimensions)
            throws IOException, InterruptedException {
        Files.deleteIfExists(part);
        // -nostdin 防止子进程等待输入；-protocol_whitelist file 禁止网络与管道协议，避免恶意文件触发外部读取；
        // 线程数全部锁为 1，限制单次抽帧的 CPU 占用，配合单线程 worker 控制整体并发。
        List<String> command = new ArrayList<>(List.of(properties.ffmpeg(), "-nostdin", "-v", "error", "-y",
                "-protocol_whitelist", "file", "-threads", "1", "-filter_threads", "1"));
        if (seek > 0) {
            command.addAll(List.of("-ss", String.format(Locale.ROOT, "%.3f", seek)));
        }
        // -frames:v 1 只取一帧；scale 用 force_original_aspect_ratio=decrease 等比缩放、
        // force_divisible_by=2 保证边长为偶数（部分编码器要求），-q:v 4 控制 JPEG 质量与体积。
        command.addAll(List.of("-i", source.toString(), "-map", stream, "-frames:v", "1",
                "-vf", "scale=" + dimensions + ":force_original_aspect_ratio=decrease:force_divisible_by=2",
                "-threads", "1", "-q:v", "4", part.toString()));
        // 丢弃 stdout 与 stderr：FFmpeg 日志量大且已用 -v error，避免管道未读导致子进程阻塞。
        Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            // 30 秒硬超时：损坏或极长文件可能让 FFmpeg 卡住，超时即视为失败，由 generate 记冷却。
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
                    && Files.isRegularFile(part) && Files.size(part) > 0;
        } finally {
            // 超时或异常时若进程仍存活，强制销毁并再等 2 秒回收，防止僵尸进程累积拖垮服务。
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * 以默认 private 缓存（1 分钟）返回图片；命中本地封面或缓存成品时调用。
     *
     * @param file 本地图片路径
     * @return 200 图片响应
     */
    private ResponseEntity<?> image(Path file) {
        return image(file, privateCache());
    }

    /** 缩略图缓存策略：private 且 maxAge 1 分钟——只缓存在客户端、不进入共享代理，短时效兼顾源片更新可见性。 */
    private static CacheControl privateCache() {
        return CacheControl.maxAge(Duration.ofMinutes(1)).cachePrivate();
    }

    /**
     * 依据扩展名设置图片 Content-Type 并以 FileSystemResource 输出文件体。
     *
     * @param file 图片文件路径
     * @param caching 缓存控制策略（命中缓存用 private 短缓存）
     * @return 200 响应；png 对应 image/png，webp 对应 image/webp，其余按 image/jpeg
     */
    private ResponseEntity<?> image(Path file, CacheControl caching) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        // 由扩展名映射内容类型：webp 单独解析以支持现代浏览器，jpg 与 jpeg 统一按 JPEG 输出。
        MediaType contentType = name.endsWith(".png") ? MediaType.IMAGE_PNG
                : name.endsWith(".webp") ? MediaType.parseMediaType("image/webp") : MediaType.IMAGE_JPEG;
        return ResponseEntity.ok().cacheControl(caching)
                .contentType(contentType).body(new FileSystemResource(file));
    }

    /** 抽帧回调：接收临时输出路径，返回是否成功产出图片；封装内嵌封面与多级时间点回退逻辑。 */
    @FunctionalInterface
    private interface Renderer {
        boolean render(Path target) throws IOException, InterruptedException;
    }

    /**
     * 构造稍后再来的空响应：带 Cache-Control 不存储与 Retry-After，供客户端轮询。
     *
     * @param status 202（生成中）或 503（队列满）
     * @param seconds Retry-After 建议等待秒数（字符串，避免日期解析开销）
     * @return 无响应体的状态响应
     */
    private static ResponseEntity<?> waitFor(HttpStatus status, String seconds) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.RETRY_AFTER, seconds).build();
    }

    /** 构造 404 空响应并禁用缓存：用于非视频、媒体缺失、冷却期失败与文件不可读，避免重复触发生成。 */
    private static ResponseEntity<?> missing() {
        return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
    }

    /**
     * 计算缓存版本摘要：对源路径、大小、修改时间、算法版本与封面流做 SHA-256 并转十六进制。
     *
     * @param value 参与摘要的原始串
     * @return 64 位十六进制摘要字符串，用作缓存文件名的一部分
     * @throws IllegalStateException SHA-256 不可用时抛出（理论不会发生），属运行环境错误
     */
    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算预览缓存版本。", exception);
        }
    }

    /**
     * Bean 销毁时立即停止 worker：shutdownNow 中断正在等待或运行的 FFmpeg，避免应用退出后残留子进程。
     * 由 PreDestroy 在容器关闭阶段调用。
     */
    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
