package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 兼容播放服务：按需把不兼容媒体用 FFmpeg 转成 HLS 流，供浏览器 hls.js 与 Android Media3 直接播放。
 * <p>架构位置：上承 CompatiblePlaybackController 的 REST 请求，下依赖 MediaIndex 定位媒体、
 * LibraryFiles 解析真实路径、MediaProbe 补探元数据与关键帧，配置取自 VenusProperties。
 * 会话以 id 存入并发 Map，单一编码线程池串行产出分片，定时清理器回收过期会话与磁盘缓存。
 * <p>会话状态机：创建为 queued，启动编码置 encoding，index.m3u8 出现即 ready（边下边播），失败置 failed，
 * 取消或回收后移出 sessions 并删目录；每次访问刷新 touched，空闲超过 15 分钟由 reap 取消。
 * <p>四档策略：audio（仅转音轨、视频 copy）、remux（音视频尽量原样重封装）、compatible（完整重编码、
 * 优先 NVENC 硬件编解码）、economy（降分辨率与码率的流畅档，兼作 HDR 色调映射与硬件失败后的软件回退）。
 * 优先硬件是为在私人服务器上以更低 CPU 实时转码，失败回退 libx264 软编，保证「总能播」。
 * <p>缓存上限 8 GiB：创建会话和编码时接近上限（留 WRITE_MARGIN 余量）即拒绝新会话或中止编码以防写满磁盘；
 * 启动时清理上次残留的会话目录，运行中 reap 删除空闲会话目录，配合分片名白名单防止目录穿越。
 */
@Service
class CompatiblePlayback {
    /** 统一日志句柄，记录编码失败、缓存触顶、等待分片超时等可运维事件。 */
    private static final Logger LOG = LoggerFactory.getLogger(CompatiblePlayback.class);
    /** 会话空闲阈值 15 分钟：超过即视为无人观看，由 reap 取消并回收，避免遗留进程长期占用磁盘。 */
    private static final Duration IDLE = Duration.ofMinutes(15);
    /** 兼容播放缓存总上限 8 GiB（8L 左移 30 位字节）：私人服务器的磁盘配额，超出即停止接收新会话。 */
    private static final long CACHE_LIMIT = 8L << 30;
    /** 写入余量 64 MiB：判定「已满」时预留的缓冲，防止编码中的会话把磁盘写到 100% 才被拦下。 */
    private static final long WRITE_MARGIN = 64L << 20;
    /** 拷贝窗口 1.5 GiB：大文件「保留原视频」时单次最多连续拷贝的数据量，用于估算可拷贝的秒数。 */
    private static final long COPY_WINDOW_BYTES = 1536L << 20;
    /** HLS 播放列表文件名；与分片名共同构成服务端、Vue hls.js、Android Media3 间的隐式契约，改名会导致三端同时失效。 */
    private static final String PLAYLIST = "index.m3u8";
    /** 可被 HLS 直接封装（视频 copy、不重编码）的视频编码集合。 */
    private static final Set<String> COPYABLE_VIDEO = Set.of("h264", "hevc", "av1");
    /** NVIDIA CUDA 硬解支持的视频编码集合；命中才启用 -hwaccel cuda，否则退回 CPU 解码。 */
    private static final Set<String> CUDA_DECODABLE_VIDEO = Set.of("h264", "hevc", "av1", "vp8", "vp9", "mpeg2video");
    /** 单线程编码线程池 + 容量 4 的有界队列：转码是 CPU/GPU 密集任务，串行避免多会话抢资源，队列满则快速拒绝。 */
    private final ThreadPoolExecutor encoder = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4));
    /** 单线程定时器：每 15 秒执行一次 reap，串行回收空闲会话，避免与编码线程并发删同一目录。 */
    private final java.util.concurrent.ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor();
    /** 会话表：以 UUID 会话 id 为键，ConcurrentHashMap 支撑 HTTP 线程、编码线程、清理线程三者并发读写。 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** 缓存根目录 dataDir/compatible-video，每个会话一个以 id 命名的子目录。 */
    private final Path cache;
    /** 全局配置：提供 ffmpeg 路径、dataDir 等。 */
    private final VenusProperties settings;
    /** 媒体索引：按 id 查媒体条目、相对路径与元数据。 */
    private final MediaIndex index;
    /** 媒体库文件访问：把相对路径解析为库内真实、可读的绝对路径（含目录穿越防护）。 */
    private final LibraryFiles library;
    /** 现场探测器：元数据缺失时补探，copy 策略下定位可起播的关键帧。 */
    private final MediaProbe probe;

    /**
     * 初始化缓存目录、清理上次进程残留并启动定时回收。
     *
     * @param settings 全局配置，提供 dataDir
     * @param index    媒体索引
     * @param library  媒体库文件访问
     * @param probe    媒体探测器
     * @throws IOException 缓存目录无法创建或残留目录无法遍历时抛出，导致服务启动失败
     */
    CompatiblePlayback(VenusProperties settings, MediaIndex index, LibraryFiles library, MediaProbe probe)
            throws IOException {
        this.settings = settings;
        this.index = index;
        this.library = library;
        this.probe = probe;
        // 缓存根目录固定为 dataDir/compatible-video；createDirectories 兼容首次启动与重启两种情形。
        cache = Files.createDirectories(settings.dataDir().toAbsolutePath().normalize().resolve("compatible-video"));
        // 启动即清理残留：进程上次异常退出会留下以 UUID 命名的会话目录与未完成分片，必须一并删除以归还 8 GiB 配额。
        try (var previous = Files.newDirectoryStream(cache)) {
            for (Path directory : previous) {
                // 仅匹配 36 位十六进制与连字符组成的 UUID 目录名，避免误删缓存根下的其他文件。
                if (directory.getFileName().toString().matches("[a-f0-9\\-]{36}")) removeDirectory(directory);
            }
        }
        // 每 15 秒（首次延迟 15 秒）跑一次 reap：周期足够短以及时释放磁盘，又不至于频繁遍历造成开销。
        cleaner.scheduleWithFixedDelay(this::reap, 15, 15, TimeUnit.SECONDS);
    }

    /**
     * 创建一个兼容播放会话：校验请求、解析媒体与音轨、按四档策略选定处理方式，并投递编码任务。
     * <p>quality 只接受 audio、remux、compatible、economy 四档；positionMs 须大于等于 0 且不超过片长。
     * 「保留原视频」两档（audio、remux）要求视频编码可被 HLS 直接封装；remux 还要求选中音轨为 aac。
     * compatible 档在用户未锁定画质时会自动降档：能直接拷贝且从关键帧起播则降为 audio，HDR 片源
     * 降为 economy 以完成色调映射。缓存接近 8 GiB 上限或编码队列满时分别返回 507、503，避免写满磁盘。
     *
     * @param mediaId 媒体 id，必须指向库内一个 video 类型的条目
     * @param owner   会话归属者（来自 Principal），后续 status、asset、cancel 均需与之匹配
     * @param input   播放选项：quality 四档之一、positionMs 起播毫秒、audioStream 指定音轨、
     *                copyVideo 是否允许拷贝原视频、keepQuality 是否锁定画质（锁定则不自动降档）
     * @return 会话当前 State（初始为 queued，含排队位次与排队等待时长）
     * @throws ResponseStatusException 参数非法（400）、媒体不存在（404）、音轨或处理方式不满足（422）、
     *               缓存已满（507）、队列已满或探测被中断（503）时抛出
     */
    State create(String mediaId, String owner, Start input) {
        // 入参白名单校验：quality 必须是四档之一，positionMs 不得为负，其余约束交给后续细分校验。
        if (input == null || (!"audio".equals(input.quality()) && !"remux".equals(input.quality()) && !"compatible".equals(input.quality())
                && !"economy".equals(input.quality()))
                || input.positionMs() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "兼容播放选项无效。");
        }
        // 只接受 video 类型媒体；找不到或非视频一律按 404 处理（复用 missing 异常）。
        var item = index.find(mediaId).filter(media -> "video".equals(media.kind())).orElseThrow(CompatiblePlayback::missing);
        // 以下涉及文件读取、ffprobe 探测与目录创建，统一把 IOException 与 InterruptedException 映射成 HTTP 错误。
        try {
            // 经 index 拿到相对路径后交给 library.find 解析为库内真实文件，内含目录穿越与可读性校验。
            var file = library.find(index.findPath(mediaId).orElseThrow(CompatiblePlayback::missing))
                    .orElseThrow(CompatiblePlayback::missing);
            // 优先用索引里已缓存的元数据，避免每次播放都启动一次 ffprobe 进程。
            var metadata = item.metadata();
            // probeRevision 不一致说明是旧版探测结果、字段可能不全，必须现场重新探测。
            if (metadata == null || metadata.probeRevision() != MediaMetadata.PROBE_REVISION) {
                metadata = probe.read(file.path(), file.mimeType());
            }
            // 起播位置不得超过片长，否则 FFmpeg 会立刻结束、产出空播放列表。
            if (input.positionMs() > 0 && metadata.durationSeconds() != null
                    && input.positionMs() >= metadata.durationSeconds() * 1000) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "播放位置超出了影片时长。");
            }
            // 按用户指定的 audioStream 精确匹配音轨；未匹配到则稍后回退到默认轨。
            var audioTracks = metadata.audioTracks();
            var audio = audioTracks.stream().filter(track -> track.streamIndex() != null
                    && track.streamIndex().equals(input.audioStream())).findFirst().orElse(null);
            // 用户显式选了音轨却找不到，直接报 400，避免悄悄换成另一条音轨。
            if (input.audioStream() != null && audio == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选音轨已不可用。");
            }
            // 未指定音轨时依次回退：默认标记轨，其次第一条轨；完全没有音轨则为 null（纯视频）。
            if (audio == null) {
                audio = audioTracks.stream().filter(MediaMetadata.Track::defaultTrack).findFirst()
                        .orElse(audioTracks.isEmpty() ? null : audioTracks.getFirst());
            }
            // 解析四档标志与视频编码，供后续前置校验与 FFmpeg 命令拼装复用。
            boolean audioOnly = "audio".equals(input.quality());
            boolean remux = "remux".equals(input.quality());
            String videoCodec = metadata.videoCodec();
            // audio 档：必须有音轨、且视频编码能被 HLS 直接封装（copy），否则无法只转音轨。
            if (audioOnly && (audio == null || videoCodec == null || !COPYABLE_VIDEO.contains(videoCodec))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此影片无法仅转换音轨。");
            }
            // remux 档：视频可 copy 且音轨本就是 aac（无需转码）才可无损重封装，否则 422。
            if (remux && (videoCodec == null || !COPYABLE_VIDEO.contains(videoCodec)
                    || audio != null && !"aac".equals(audio.codec()))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此影片无法同时保留原视频和音轨。");
            }
            // 创建前先查全局缓存；达到 8 GiB 减去 64 MiB 余量即拒绝新会话，防止多会话并发写满磁盘。
            if (cacheBytes() >= CACHE_LIMIT - WRITE_MARGIN) {
                throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "兼容播放缓存已满，请关闭其他播放会话。");
            }
            // 用随机 UUID 作为会话 id 兼缓存子目录名，不可枚举，避免会话间串扰。
            String id = UUID.randomUUID().toString();
            // quality 另存一份可变副本，下面可能自动降档，但 input 中的原始请求保持不变。
            String quality = input.quality();
            // 仅 compatible 档且用户未锁定画质时自动降档，把重编码降级为更省资源的处理方式。
            if (!input.keepsQuality() && "compatible".equals(quality)) {
                // 从 0 起播且分辨率、帧率、码率、像素格式都达标时可直接 copy 视频，只转音轨最省资源。
                if (input.copyVideo() && canCopy(metadata, input.positionMs())) quality = "audio";
                // HDR 片源改用 economy 档做色调映射到 SDR；硬件链路不擅长 tonemap，故走软件编码。
                else if (hdr(metadata)) quality = "economy";
            }
            // 组装会话对象；目录取 cache/id，sourceBytes 用于后续估算 copy 窗口可连续拷贝的秒数。
            var session = new Session(id, mediaId, owner, input, audio, metadata, quality, cache.resolve(id), item.sizeBytes());
            // 记录降档原因供前端提示：HDR 自动改用流畅档完成色调映射。
            if ("compatible".equals(input.quality()) && "economy".equals(quality)) {
                session.reason = "HDR 影片使用流畅档完成色调映射。";
            }
            // 先建会话专属目录再注册进 sessions，保证并发查询不会看到「已注册但目录未建」的中间态。
            Files.createDirectory(session.directory);
            // 注册到并发表，此后 status、asset、cancel 才能按 id 找到会话。
            sessions.put(id, session);
            // 投递编码任务：单线程池 + 容量 4 的有界队列，排队过多会被拒绝。
            try {
                // 任务持有会话与源文件绝对路径，运行期据此拼装 FFmpeg 命令。
                var task = new EncoderTask(session, file.path());
                // 先记 task 再 execute：reap 与 state 需要据此判断任务是否仍在队列里。
                session.task = task;
                // 提交到单线程编码器；队列已满时抛 RejectedExecutionException。
                encoder.execute(task);
            } catch (RejectedExecutionException exception) {
                // 队列满：回滚刚注册的会话与目录，返回 503，不留下无任务的僵尸会话。
                sessions.remove(id);
                removeDirectory(session.directory);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "兼容播放队列已满，请稍后重试。");
            }
            // 返回初始 State（queued），前端据此开始轮询 status。
            return state(session);
        } catch (IOException exception) {
            // 文件不可读、探测失败或目录创建失败统一映射为 422。
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "影片或兼容播放缓存不可读。");
        } catch (InterruptedException exception) {
            // 探测线程被中断：恢复中断标志供容器感知，不静默吞掉中断。
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "影片探测已中断。");
        }
    }

    /**
     * 判断某档是否为「保留原视频」档（audio 与 remux），这两档都不重编码视频流。
     *
     * @param quality 处理档位
     * @return quality 为 audio 或 remux 时返回 true
     */
    private static boolean copiesVideo(String quality) {
        return "audio".equals(quality) || "remux".equals(quality);
    }

    /**
     * 判断能否在 HLS 中直接拷贝原视频流（不重编码），用于 compatible 档自动降为 audio 档。
     * <p>条件：从头播放、H.264 加 yuv420p、分辨率不超过 1080p、帧率不超过 60、码率不超过 8 Mbps。
     * 这些约束对应浏览器 hls.js 与 Android Media3 的广泛兼容面，任一不满足都必须重编码。
     *
     * @param metadata 媒体元数据
     * @param position 起播位置（毫秒）；非 0 时因需定位关键帧而不允许直接 copy
     * @return 全部约束满足时返回 true
     */
    private static boolean canCopy(MediaMetadata metadata, long position) {
        // 非 0 起播需 -ss 定位，copy 无法保证从关键帧精确切入，故只接受从头播放。
        return position == 0 && "h264".equals(metadata.videoCodec()) && "yuv420p".equals(metadata.pixelFormat())
                && metadata.width() != null && metadata.height() != null
                && Math.max(metadata.width(), metadata.height()) <= 1920
                && Math.min(metadata.width(), metadata.height()) <= 1080
                && metadata.frameRate() != null && metadata.frameRate() <= 60
                && metadata.bitrate() != null && metadata.bitrate() <= 8_000_000;
    }

    /**
     * 判断是否为 HDR 片源（PQ 的 smpte2084 或 HLG 的 arib-std-b67 传递函数）。
     *
     * @param metadata 媒体元数据
     * @return 属于 HDR 传递函数时返回 true，需要色调映射为 SDR
     */
    private static boolean hdr(MediaMetadata metadata) {
        // 命中任一 HDR 传递函数即走 economy 档做 tonemap，避免普通播放器出现灰暗或过曝画面。
        return "smpte2084".equals(metadata.colorTransfer()) || "arib-std-b67".equals(metadata.colorTransfer());
    }

    /**
     * 查询会话当前状态，供前端轮询播放相位、队列位次与错误信息。
     *
     * @param mediaId 媒体 id，须与会话绑定一致
     * @param owner   会话归属者，须与创建时一致
     * @param id      会话 id
     * @return 会话当前 State 快照
     * @throws ResponseStatusException 会话不存在、已取消或归属不匹配时抛出 404
     */
    State status(String mediaId, String owner, String id) {
        return state(require(mediaId, owner, id));
    }

    /**
     * 把 Session 快照成对外 State，并计算它在编码队列中的位次 ahead。
     *
     * @param session 目标会话
     * @return 含相位、画质、起播点、播放列表地址、排队位次等的状态快照
     */
    private State state(Session session) {
        // 当前正在编码的任务数作为排队基数。
        int ahead = encoder.getActiveCount();
        // 遍历等待队列，找到本会话任务即返回其位次；找不到说明已开始或已结束，ahead 传 null。
        for (Runnable task : encoder.getQueue()) {
            if (task == session.task) return session.state(ahead);
            ahead++;
        }
        return session.state(null);
    }

    /**
     * 校验分片名并返回会话目录下对应文件的真实路径，供 Controller 以 FileSystemResource 输出。
     *
     * @param mediaId 媒体 id，须与会话绑定一致
     * @param owner   会话归属者
     * @param id      会话 id
     * @param name    请求的资源名，只允许 index.m3u8、init.mp4 或 segment-六位序号.ts 与 m4s
     * @return 缓存目录内该分片的 Path
     * @throws ResponseStatusException 名称不在白名单、会话无效或文件不存在（含符号链接）时抛出 404
     */
    Path asset(String mediaId, String owner, String id, String name) {
        // 分片名白名单正则：只接受固定前缀加六位数字加固定后缀，杜绝 .. 等路径片段造成目录穿越读取任意文件。
        if (!PLAYLIST.equals(name) && !"init.mp4".equals(name) && !name.matches("segment-[0-9]{6}\\.(ts|m4s)")) throw missing();
        // 会话归属校验（require）同时刷新 touched，防止播放中的会话被 reap 误判为空闲。
        var session = require(mediaId, owner, id);
        // 名称已通过白名单，resolve 只会在会话目录内拼出目标文件，不会越出缓存目录。
        Path result = session.directory.resolve(name);
        // NOFOLLOW_LINKS 拒绝符号链接，避免缓存目录被软链指向库外文件导致越权读取。
        if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) throw missing();
        return result;
    }

    /**
     * 取消会话：仅在 mediaId 与 owner 都匹配时才真正取消，避免跨用户或跨媒体误关他人会话。
     *
     * @param mediaId 媒体 id
     * @param owner   会话归属者
     * @param id      会话 id；不存在或归属不符时静默忽略，保证 DELETE 幂等
     */
    void cancel(String mediaId, String owner, String id) {
        // 归属双重校验：会话存在且媒体、用户都吻合才取消，否则不产生任何副作用。
        var session = sessions.get(id);
        if (session != null && session.mediaId.equals(mediaId) && session.owner.equals(owner)) cancel(session);
    }

    /**
     * 按 id 取出会话并校验归属，供 status 与 asset 复用；成功访问会刷新活跃时间。
     *
     * @param mediaId 媒体 id，须与会话绑定一致
     * @param owner   会话归属者，须与创建时一致
     * @param id      会话 id
     * @return 校验通过的会话
     * @throws ResponseStatusException 会话不存在、已取消或归属不匹配时抛出 404
     */
    private Session require(String mediaId, String owner, String id) {
        var session = sessions.get(id);
        // 三重校验挡住已取消、媒体不符、用户不符的会话，统一以 404 响应，不泄露会话是否存在。
        if (session == null || session.cancelled || !session.mediaId.equals(mediaId) || !session.owner.equals(owner)) {
            throw missing();
        }
        // 每次合法访问刷新 touched，reap 据此判断会话仍在被播放、不应回收。
        session.touched = System.currentTimeMillis();
        return session;
    }

    /**
     * 构造统一的 404 响应，屏蔽「媒体不存在」与「会话不存在」的差异，避免会话 id 被枚举探测。
     *
     * @return 状态码 404 的 ResponseStatusException
     */
    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到影片或兼容播放会话。");
    }

    /**
     * 真正执行取消：置取消标志、尽量从编码队列摘除任务、并强杀正在运行的 FFmpeg 进程。
     *
     * @param session 待取消的会话
     */
    private void cancel(Session session) {
        // 先置 cancelled，编码循环与 encode 每轮都会检查它并尽快退出。
        session.cancelled = true;
        // 若任务仍排队（尚未开跑），从队列移除并直接标记 done，使 reap 能立即回收目录。
        if (session.task != null && encoder.remove(session.task)) session.done = true;
        var process = session.process;
        // 已在运行的 FFmpeg 必须强制销毁，否则会继续写分片、占用 GPU 与磁盘。
        if (process != null) process.destroyForcibly();
    }

    /**
     * 定时回收：取消空闲超过 15 分钟的会话，并删除已结束会话的缓存目录。
     * <p>每 15 秒执行一次：周期远小于 15 分钟空闲阈值，能及时释放磁盘，又不至于高频遍历缓存。
     * 只有 cancelled 且 done（任务确已停止）才删目录，避免与仍在写分片的 FFmpeg 抢文件。
     */
    private void reap() {
        // 计算空闲截止时间戳：touched 早于它即视为无人观看。
        long expiry = System.currentTimeMillis() - IDLE.toMillis();
        for (var session : sessions.values()) {
            // 空闲超时先取消（触发进程强杀、任务摘除）。
            if (session.touched < expiry) cancel(session);
            // 已取消且编码任务确已结束才删目录；remove(key, value) 只删当前引用，不误删同 id 的新会话。
            if (session.cancelled && session.done && removeDirectory(session.directory)) sessions.remove(session.id, session);
        }
    }

    /**
     * 统计缓存目录当前占用的字节数，用于创建会话与编码过程中的容量上限判定。
     * <p>遍历缓存树累加所有普通文件大小；FFmpeg 以 temp_file 方式原子替换刚写完的分片，
     * 遍历期间文件可能瞬间消失，因此 NoSuchFileException 一律忽略，只有其他 IO 异常才上抛。
     *
     * @return 缓存目录内所有普通文件的字节总数
     * @throws IOException 遍历缓存目录时发生非「文件消失」类 IO 错误时抛出
     */
    private long cacheBytes() throws IOException {
        // 累加器：只统计普通文件，目录本身不计入占用。
        long total = 0;
        // Files.walk 惰性遍历，try-with-resources 保证底层目录流被关闭。
        try (var paths = Files.walk(cache)) {
            // 用迭代器逐个取出路径，便于在循环内针对单个文件捕获异常。
            for (var next = paths.iterator(); next.hasNext();) {
                Path file = next.next();
                // 单个文件的判定与取大小可能因分片被原子替换而失败，故单独包一层 try。
                try {
                    // NOFOLLOW_LINKS 排除符号链接，只累加真实普通文件大小。
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) total += Files.size(file);
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // FFmpeg 会原子替换刚写完的分片。
                    // 该异常属正常竞态，忽略即可，不影响缓存总量估算。
                }
            }
        } catch (java.io.UncheckedIOException exception) {
            // Files.walk 惰性遍历会把 IO 异常包成 UncheckedIOException，需解包判断根因。
            // 仅当根因不是「文件消失」时才重新抛出，其余按可忽略竞态处理。
            if (!(exception.getCause() instanceof java.nio.file.NoSuchFileException)) throw exception.getCause();
        }
        // 返回累计字节数，供与 CACHE_LIMIT 减 WRITE_MARGIN 的阈值比较。
        return total;
    }

    /**
     * 删除会话缓存目录及其中的文件（单层遍历，会话目录内只有分片文件、无子目录）。
     *
     * @param directory 待删除的会话目录
     * @return 全部删除成功返回 true；目录不存在视为已清理返回 true；任一删除失败返回 false，供 reap 下轮重试
     */
    private boolean removeDirectory(Path directory) {
        // NOFOLLOW_LINKS 防止误删指向库外的符号链接目录。
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return true;
        // 先删目录内所有文件；FFmpeg 可能仍在写，删除失败即返回 false，留待下轮回收。
        try (var parts = Files.newDirectoryStream(directory)) {
            for (Path part : parts) Files.deleteIfExists(part);
        } catch (IOException exception) {
            return false;
        }
        // 再删目录本身；目录非空（新分片刚落盘）时删除失败，同样留待下次回收。
        try {
            Files.deleteIfExists(directory);
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    /**
     * 清空一次编码尝试留下的分片与播放列表，供「处理方式失败后降档重试」复用同一会话目录。
     *
     * @param session 目标会话
     * @throws IOException 目录无法遍历或文件无法删除时抛出，由 EncoderTask 统一标记为失败
     */
    private void clearAttempt(Session session) throws IOException {
        // 只删文件不删目录本身，保留会话目录以便紧接着用新参数重新编码。
        try (var parts = Files.newDirectoryStream(session.directory)) {
            for (Path part : parts) Files.deleteIfExists(part);
        }
    }

    /**
     * 编码任务：在单线程编码器里把一个会话的源文件转成 HLS 分片，并维护会话状态机与失败回退。
     * <p>作为非静态内部类持有外部 CompatiblePlayback 的引用，便于直接访问 sessions、cacheBytes 等；
     * run 全程只写自己持有的 session，状态字段用 volatile 保证对 HTTP 查询线程可见。
     */
    private final class EncoderTask implements Runnable {
        /** 本任务驱动的会话，所有进度与状态都写回它。 */
        private final Session session;
        /** 待转码源文件的绝对路径。 */
        private final Path source;

        /**
         * @param session 本任务对应的会话
         * @param source  源文件绝对路径
         */
        EncoderTask(Session session, Path source) {
            this.session = session;
            this.source = source;
        }

        /**
         * 任务主体：推进会话状态机，先按选定档位编码，失败则在允许时降档用软件转码重试。
         * <p>对「保留原视频」档先定位关键帧并估算可连续拷贝的秒数；编码成功即结束，
         * 失败且满足回退条件（硬件尝试失败、或用户未锁定画质且尚非 economy 档）时清空产物、
         * 切到 economy 软件编码再试一次；最终失败置 failed，取消则不覆盖状态。
         * finally 置 done，并让被取消的会话立即从表中移除、删除目录。
         */
        @Override
        public void run() {
            try {
                // 任务真正开跑：相位从 queued 转 encoding，并记录启动时间供排队等待时长计算。
                session.phase = "encoding";
                session.startedAt = System.currentTimeMillis();
                // input.quality 是用户请求档；audio 与 remux 两档需要保留原视频（copy）。
                boolean preserveVideo = copiesVideo(session.input.quality());
                if (preserveVideo) {
                    // copy 必须从关键帧切入，否则片头花屏；定位不到关键帧直接判失败。
                    Long start = probe.keyframeBefore(source, session.input.positionMs());
                    if (start == null) {
                        session.error = "无法定位可保留原画的关键帧。";
                        session.phase = "failed";
                        return;
                    }
                    session.startMs = start;
                    var duration = session.metadata.durationSeconds();
                    // 大文件限制单次 copy 的数据量：估算码率，算出 1.5 GiB 窗口能覆盖的秒数，避免长时间占满磁盘。
                    if (duration != null && session.sourceBytes > COPY_WINDOW_BYTES) {
                        double bytesPerSecond = session.sourceBytes / duration;
                        var bitrate = session.metadata.bitrate();
                        if (bitrate != null) bytesPerSecond = Math.max(bytesPerSecond, bitrate / 8.0);
                        // 秒数夹在 15 到 360 之间，且不会超出片尾；只拷这一段，播完由前端决定是否续播。
                        int seconds = (int) Math.max(15, Math.min(360, COPY_WINDOW_BYTES / bytesPerSecond));
                        if (start / 1000.0 + seconds + 1 < duration) session.copyDurationSeconds = seconds;
                    }
                }
                // 仅重编码档（非 copy）且非 HDR 才启用硬件：HDR 的 tonemap 走软件链路。
                boolean hardware = !copiesVideo(session.quality) && !hdr(session.metadata);
                // 先按 hardware 决定 nvenc 或 libx264 编码；被取消或首轮成功即结束。
                if (session.cancelled || encode(session, source, hardware)) return;
                // 首轮失败后的软件回退：copy 档不回退；硬件失败、或用户未锁画质且尚非 economy 时才重试。
                if (!session.cancelled && !preserveVideo
                        && (hardware || !session.input.keepsQuality() && !"economy".equals(session.quality))
                        && !"ready".equals(session.phase)) {
                    // 清空上一轮残留分片，避免新旧播放列表混在一起。
                    clearAttempt(session);
                    // 未锁定画质则降到 economy（低分辨率、低码率），提高软编成功率。
                    if (!session.input.keepsQuality()) session.quality = "economy";
                    // 记录降档原因，前端可提示用户画质为何变化。
                    if (session.reason == null) session.reason = "上一处理方式失败，正在尝试软件转码。";
                    // 用 hardware=false 强制走 libx264 软件编码重试。
                    if (encode(session, source, false)) return;
                }
                // 两次尝试都失败且未被取消：置 failed 并给出可操作的提示。
                if (!session.cancelled) {
                    session.error = "无法生成兼容视频，请试试其他音轨或使用外部播放器。";
                    session.phase = "failed";
                }
            } catch (IOException exception) {
                // 缓存或编码器 IO 异常：仅未取消时记 failed 并告警，取消属预期行为不刷错误。
                if (!session.cancelled) {
                    session.error = "兼容播放缓存或编码器不可用。";
                    session.phase = "failed";
                    LOG.warn("影片 {} 的兼容播放失败：{}", session.mediaId, exception.getMessage());
                }
            } catch (InterruptedException exception) {
                // 恢复中断状态，不静默吞掉；finally 仍会置 done，保证会话可被回收。
                Thread.currentThread().interrupt();
            } finally {
                // done 是 reap 删除目录的前提，确保任务确已停止才允许清理。
                session.done = true;
                // 取消场景就地清理并移出表；成功会话的目录留给播放，待空闲超时由 reap 删除。
                if (session.cancelled && removeDirectory(session.directory)) sessions.remove(session.id, session);
            }
        }
    }

    /**
     * 启动一次 FFmpeg 编码并守候到进程结束，期间推进 ready 相位、监控分片进度与缓存容量。
     * <p>每 250 毫秒轮询进程：一旦 index.m3u8 出现即置 ready 支持边下边播；播放列表 75 秒
     * 无更新判定为卡死并放弃；每秒检查一次缓存是否触及 8 GiB 上限。进程正常退出且播放列表存在才算成功。
     * finally 强制销毁仍存活的进程并清空 session.process，杜绝僵尸 FFmpeg。
     *
     * @param session  目标会话
     * @param source   源文件绝对路径
     * @param hardware 是否优先使用 NVENC 硬件编码；false 走 libx264 软件编码
     * @return 进程退出码为 0 且播放列表已生成返回 true；取消、超时、缓存触顶或失败返回 false
     * @throws IOException          启动 FFmpeg、读日志或统计缓存失败时抛出
     * @throws InterruptedException 等待进程期间被中断时抛出
     */
    private boolean encode(Session session, Path source, boolean hardware) throws IOException, InterruptedException {
        // 二次校验取消状态：任务可能在上次检查之后才被取消。
        if (session.cancelled) return false;
        // 记录本轮编码器：copy 档不编码，其余按 hardware 选 nvenc 或 libx264，供 State 展示。
        session.encoder = copiesVideo(session.quality) ? "copy" : hardware ? "nvenc" : "libx264";
        // FFmpeg 的 stderr 重定向到会话目录内 ffmpeg.log，失败时读取开头片段用于告警。
        Path log = session.directory.resolve("ffmpeg.log");
        // 以会话目录为工作目录启动 FFmpeg，分片、初始化段与播放列表都相对落在该目录内。
        var process = new ProcessBuilder(command(session, source, hardware)).directory(session.directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(log.toFile()).start();
        // 暴露进程引用，cancel 可据此 destroyForcibly 立即终止编码。
        session.process = process;
        // 守候循环与进程回收放在同一 try，finally 保证任何路径都不残留 FFmpeg 进程。
        try {
            // 三个时间基准：上次缓存体检时刻、最近一次分片更新时刻、播放列表上次修改时间戳。
            long check = 0;
            long fileChanged = System.nanoTime();
            long lastPlaylist = 0;
            // 每 250 毫秒轮询一次：既不漏掉 ready 时机，也不至于忙等拖高 CPU。
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                // 每轮先看取消标志，及时让出线程、终止守候。
                if (session.cancelled) return false;
                Path playlist = session.directory.resolve(PLAYLIST);
                // 播放列表出现即代表已有可播分片，置 ready 让客户端可以边编码边拉流。
                if (Files.isRegularFile(playlist)) {
                    session.phase = "ready";
                    long stamp = Files.getLastModifiedTime(playlist).toMillis();
                    // 时间戳变化说明 FFmpeg 又写入了新分片，刷新卡死计时基准。
                    if (stamp != lastPlaylist) {
                        lastPlaylist = stamp;
                        fileChanged = System.nanoTime();
                    }
                }
                // 75 秒没有任何分片更新视为编码卡死：放弃本轮，交由上层降档重试。
                if (System.nanoTime() - fileChanged > TimeUnit.SECONDS.toNanos(75)) {
                    LOG.warn("影片 {} 的兼容编码等待分片超时。", session.mediaId);
                    return false;
                }
                // 每秒一次的缓存体检，避免每 250 毫秒都遍历整个缓存目录。
                if (System.nanoTime() - check > TimeUnit.SECONDS.toNanos(1)) {
                    check = System.nanoTime();
                    // 缓存达到 8 GiB 减去余量即主动中止，宁可失败也不写满磁盘。
                    if (cacheBytes() >= CACHE_LIMIT - WRITE_MARGIN) {
                        session.reason = "兼容播放缓存已达到容量上限。";
                        LOG.warn("兼容播放缓存已达到容量上限。");
                        return false;
                    }
                }
            }
            // 进程已退出：退出码为 0 且播放列表存在才算真正成功。
            if (process.exitValue() == 0 && Files.isRegularFile(session.directory.resolve(PLAYLIST))) {
                // 再次确认 ready（守候循环里可能已置过），确保状态机一致。
                session.phase = "ready";
                return true;
            }
            // 失败且非取消：读取 ffmpeg.log 开头片段用于告警，便于定位编码器报错。
            if (!session.cancelled) {
                try (var input = Files.newInputStream(log)) {
                    // 按 UTF-8 解码、去掉首尾空白，并截断为 1600 字节避免把超长日志写进日志文件。
                    var detail = new String(input.readNBytes(1600), java.nio.charset.StandardCharsets.UTF_8).strip();
                    LOG.warn("影片 {} 的兼容编码失败（{}）：{}", session.mediaId, process.exitValue(), detail);
                }
            }
            // 本轮编码失败，返回 false 让 run 决定是否降档重试。
            return false;
        } finally {
            // 任何退出路径都要回收进程，防止 FFmpeg 残留占用 GPU 与句柄。
            if (process.isAlive()) {
                // 强杀后最多等 2 秒让其收敛，避免留下僵尸进程。
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            // 清空引用，cancel 不再对已结束进程重复销毁。
            session.process = null;
        }
    }

    /**
     * 按会话档位拼装完整的 FFmpeg 命令行参数列表，交给 ProcessBuilder 直接启动、不经 shell。
     * <p>四档差异：copy 档（audio、remux）用 -c:v copy 原样封装视频；重编码档按 hardware 选
     * h264_nvenc 或 libx264，economy 档把分辨率、码率、帧率减半。HDR 片源先做 zscale 加 tonemap
     * 转 SDR。播放列表与分片命名由服务端生成，并与资源端点的白名单保持一致。
     * 网页和安卓播放器使用会话返回的播放清单地址，由清单提供分片地址。
     *
     * @param session  携带档位、起播点、音轨、元数据的会话
     * @param source   源文件绝对路径
     * @param hardware 是否启用 NVENC 硬编与 CUDA 硬解
     * @return 供 ProcessBuilder 使用的参数列表
     */
    private List<String> command(Session session, Path source, boolean hardware) {
        // 解析本轮档位：copy 表示保留原视频，economy 表示降规格的流畅档。
        boolean copy = copiesVideo(session.quality);
        boolean economy = "economy".equals(session.quality);
        // 是否走 CUDA 硬解取决于源编码：只有命中 CUDA_DECODABLE_VIDEO 且启用 hardware 时才加 -hwaccel cuda。
        // ProRes 等素材用 CPU 解码，仍可由 NVENC 编码兼容流。
        String codec = session.metadata.videoCodec();
        boolean hardwareDecode = hardware && codec != null && CUDA_DECODABLE_VIDEO.contains(codec);
        // 基础参数：-nostdin 防阻塞、-protocol_whitelist file 禁网络协议、-y 覆盖、限制线程数避免占满 CPU。
        var args = new ArrayList<>(List.of(settings.ffmpeg(), "-nostdin", "-hide_banner", "-loglevel", "error",
                "-y", "-protocol_whitelist", "file", "-threads", "4", "-filter_threads", "2"));
        // 命中 CUDA 可解编码且启用硬件时，让解码输出留在显存（cuda），减少 CPU 与显存间反复拷贝。
        if (hardwareDecode) args.addAll(List.of("-hwaccel", "cuda", "-hwaccel_output_format", "cuda"));
        // 有起播偏移才加 -ss 做输入侧快速定位；copy 档额外用 -noaccurate_seek 保留原始时间戳。
        if (session.startMs > 0) {
            // 向关键帧后取一毫秒，避免时间戳舍入让 FFmpeg 退到前一个关键帧。
            long seekMs = copy ? session.startMs + 1 : session.startMs;
            args.addAll(List.of("-ss", String.format(Locale.ROOT, "%.3f", seekMs / 1000.0)));
            if (copy) args.add("-noaccurate_seek");
        }
        // 输入文件与视频流映射：只取首个视频流 0:V:0，忽略封面图等附加视频流。
        args.addAll(List.of("-i", source.toString(), "-map", "0:V:0"));
        // 有选中音轨才映射音频：指定流索引用 0:N，未指定时用 0:a:0 取第一条。
        if (session.audio != null) {
            args.addAll(List.of("-map", session.audio.streamIndex() == null ? "0:a:0" : "0:" + session.audio.streamIndex()));
        }
        // copy 分支：视频不重编码；HEVC 需补 hvc1 标签；-t 限制前面估算出的拷贝窗口时长。
        if (copy) {
            args.addAll(List.of("-c:v", "copy"));
            // HEVC 在 MP4/HLS 中需把 tag 写成 hvc1，否则部分浏览器不识别。
            if ("hevc".equals(session.metadata.videoCodec())) args.addAll(List.of("-tag:v", "hvc1"));
            // 仅当估算出的拷贝窗口有效时才限制输出时长。
            if (session.copyDurationSeconds > 0) args.addAll(List.of("-t", Integer.toString(session.copyDurationSeconds)));
        } else {
            // 重编码分支规格：economy 档 30fps、720p，其余 60fps、1080p。
            int maximumFps = economy ? 30 : 60;
            int width = economy ? 1280 : 1920;
            int height = economy ? 720 : 1080;
            // 源帧率超过上限时先用 fps 滤镜降帧，否则不额外处理。
            var fps = session.metadata.frameRate();
            String filter = fps == null || fps > maximumFps ? "fps=" + maximumFps + "," : "";
            // HDR 片源：先转线性光、用 hable 做色调映射，再转回 bt709 有限范围，得到普通 SDR 画面。
            if (hdr(session.metadata)) {
                filter += "zscale=transfer=linear:npl=100,format=gbrpf32le,tonemap=tonemap=hable,"
                        + "zscale=primaries=bt709:transfer=bt709:matrix=bt709:range=limited,";
            }
            // 缩放滤镜：硬解用 scale_cuda 输出 nv12，软解用 scale 输出 yuv420p；保持宽高比且尺寸取偶数。
            filter += (hardwareDecode ? "scale_cuda" : "scale") + "='min(iw," + width + ")':'min(ih," + height
                    + ")':force_original_aspect_ratio=decrease:force_divisible_by=2"
                    + (hardwareDecode ? ":format=nv12" : ",format=yuv420p");
            // 编码器按 hardware 选 h264_nvenc 或 libx264；GOP 设为帧率乘 4、每 4 秒强制关键帧，便于分片对齐与拖动。
            args.addAll(List.of("-vf", filter, "-c:v", hardware ? "h264_nvenc" : "libx264",
                    "-preset", hardware ? "p4" : "veryfast", "-profile:v", "high", "-b:v", economy ? "3M" : "6M",
                    "-maxrate", economy ? "4M" : "8M", "-bufsize", economy ? "6M" : "12M",
                    "-threads", "4", "-g", Integer.toString(maximumFps * 4),
                    "-force_key_frames", "expr:gte(t,n_forced*4)"));
        }
        // remux 档音轨本就是 aac，直接 copy；其余档统一转 aac 双声道 48kHz、160k，保证跨端兼容。
        if ("remux".equals(session.quality)) args.addAll(List.of("-c:a", "copy"));
        else args.addAll(List.of("-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "160k"));
        // HLS 输出：4 秒一片、event 列表可边写边播、independent_segments 让每片可独立解码、temp_file 原子落盘。
        args.addAll(List.of("-sn", "-dn", "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "event",
                "-hls_flags", "independent_segments+temp_file"));
        // 调整播放列表或分片命名时同步更新服务端的资源白名单。
        if (copy) {
            // copy 档用 fMP4 分片：init.mp4 为初始化段，segment-六位序号.m4s 为媒体分片。
            args.addAll(List.of("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4",
                    "-hls_segment_filename", "segment-%06d.m4s"));
        } else {
            // 重编码档用 MPEG-TS 分片 segment-六位序号.ts，兼容性最广。
            args.addAll(List.of("-hls_segment_filename", "segment-%06d.ts"));
        }
        // 播放列表固定命名 index.m3u8，作为命令最后一个参数交给 FFmpeg。
        args.add(PLAYLIST);
        // 返回完整参数列表；ProcessBuilder 直接启动而不经 shell，规避命令参数注入风险。
        return args;
    }

    /**
     * 容器销毁时的收尾：停掉定时清理器、取消全部会话并强杀其 FFmpeg、最后关闭编码线程池。
     * <p>顺序上先停 cleaner 避免它在关闭过程中再遍历 sessions，再逐个 cancel 触发进程销毁，
     * 最后 shutdownNow 中断正在执行的编码任务，防止服务退出后留下孤儿 FFmpeg 进程。
     */
    @PreDestroy
    void shutdown() {
        // 先停定时清理线程，避免关闭期间与会话遍历相互干扰。
        cleaner.shutdownNow();
        // 逐个取消存活会话，cancel 会 destroyForcibly 掉各自正在运行的 FFmpeg。
        sessions.values().forEach(this::cancel);
        // 中断并关闭编码线程池，结束可能仍在运行的 EncoderTask。
        encoder.shutdownNow();
    }

    /**
     * 创建兼容播放会话的请求体。
     *
     * @param quality     四档之一：audio、remux、compatible、economy
     * @param positionMs  起播位置（毫秒），须大于等于 0
     * @param audioStream 指定的音轨流索引；null 表示由服务端选择默认轨
     * @param copyVideo   是否允许 compatible 档自动降为「视频 copy」的 audio 档
     * @param keepQuality 是否锁定画质、禁止自动降档；用 Boolean 以区分「未传」与显式 false
     */
    record Start(String quality, long positionMs, Integer audioStream, boolean copyVideo, Boolean keepQuality) {
        /**
         * keepQuality 是否为显式 true；用 Boolean.TRUE.equals 避免 null 触发空指针。
         *
         * @return 仅当请求显式要求锁定画质时返回 true
         */
        boolean keepsQuality() {
            return Boolean.TRUE.equals(keepQuality);
        }
    }

    /**
     * 对外暴露的会话状态快照。
     *
     * @param id          会话 id
     * @param phase       相位：queued、encoding、ready、failed
     * @param quality     实际采用的档位（可能因自动降档与请求档不同）
     * @param startMs     实际起播位置（毫秒）
     * @param continues   copy 档是否限制了单次拷贝窗口，true 表示播完需由前端决定是否续播
     * @param playlistUrl 就绪后的 index.m3u8 相对地址；未就绪时为 null
     * @param error       失败原因；无错误时为 null
     * @param ahead       仍在排队时的队列位次；已开始或已结束为 null
     * @param queueWaitMs 从创建到开始编码的排队等待时长（毫秒）
     * @param encoder     本轮所用编码器：copy、nvenc 或 libx264
     * @param reason      降档或中止原因；无则为 null
     */
    record State(String id, String phase, String quality, long startMs, boolean continues, String playlistUrl, String error,
                 Integer ahead, long queueWaitMs, String encoder, String reason) {
    }

    /**
     * 单个兼容播放会话的可变状态容器。
     * <p>身份类字段（id、mediaId、owner、input、audio、metadata、directory、sourceBytes、createdAt）
     * 一经创建不再变，用 final；运行期字段全部用 volatile，因为编码线程写、HTTP 查询线程读，
     * volatile 保证跨线程可见性，避免相位、取消标志、进程引用读到陈旧值。
     * phase 取值 queued、encoding、ready、failed；cancelled 与 done 共同决定 reap 能否回收目录。
     */
    private static final class Session {
        /** 会话 id，兼缓存子目录名，随机 UUID。 */
        final String id;
        /** 绑定的媒体 id，用于归属校验与播放列表 URL 拼接。 */
        final String mediaId;
        /** 归属用户（Principal 名称），防止他人访问或取消会话。 */
        final String owner;
        /** 创建时的原始请求，档位、起播点、音轨选择都从它读取。 */
        final Start input;
        /** 最终选定的音轨；null 表示无音轨。 */
        final MediaMetadata.Track audio;
        /** 媒体元数据，用于判定可拷贝性、HDR、帧率等。 */
        final MediaMetadata metadata;
        /** 会话专属缓存目录 cache/id，存放分片、初始化段、播放列表与日志。 */
        final Path directory;
        /** 源文件字节数，用于估算 copy 窗口能覆盖的秒数。 */
        final long sourceBytes;
        /** 创建时刻（毫秒时间戳），用于计算排队等待时长。 */
        final long createdAt = System.currentTimeMillis();
        /** 编码任务真正启动的时刻（毫秒）；0 表示尚未开始。 */
        volatile long startedAt;
        /** 本轮编码器名称：copy、nvenc 或 libx264。 */
        volatile String encoder;
        /** 降档或中止原因，供前端提示。 */
        volatile String reason;
        /** 实际起播位置（毫秒）；copy 档会被对齐到关键帧。 */
        volatile long startMs;
        /** copy 档单次输出时长（秒）；0 表示不限制、拷到片尾。 */
        volatile int copyDurationSeconds;
        /** 最近一次被访问的时间戳（毫秒），reap 据此判断空闲是否超过 15 分钟。 */
        volatile long touched = System.currentTimeMillis();
        /** 状态机相位：queued、encoding、ready、failed。 */
        volatile String phase = "queued";
        /** 实际采用的档位，可能因自动降档或失败回退而变化。 */
        volatile String quality;
        /** 失败原因；成功或进行中为 null。 */
        volatile String error;
        /** 当前运行的 FFmpeg 进程引用，cancel 据此强杀；结束或取消后置 null。 */
        volatile Process process;
        /** 提交的编码任务引用，state 用它在队列中定位位次，cancel 用它从队列移除。 */
        volatile Runnable task;
        /** 是否已请求取消；编码循环每轮检查。 */
        volatile boolean cancelled;
        /** 编码任务是否已结束；reap 只在 cancelled 且 done 时删目录。 */
        volatile boolean done;

        /**
         * @param id          会话 id
         * @param mediaId     媒体 id
         * @param owner       归属用户
         * @param input       原始请求
         * @param audio       选定音轨
         * @param metadata    元数据
         * @param quality     初始档位
         * @param directory   会话缓存目录
         * @param sourceBytes 源文件字节数
         */
        Session(String id, String mediaId, String owner, Start input, MediaMetadata.Track audio, MediaMetadata metadata,
                String quality, Path directory, long sourceBytes) {
            this.id = id;
            this.mediaId = mediaId;
            this.owner = owner;
            this.input = input;
            this.audio = audio;
            this.metadata = metadata;
            this.quality = quality;
            this.directory = directory;
            this.sourceBytes = sourceBytes;
            // 起播点初始化为请求位置；copy 档稍后会被对齐到关键帧。
            this.startMs = input.positionMs();
        }

        /**
         * 把会话当前可变状态打包成 State 快照，供 Controller 返回给前端。
         *
         * @param ahead 排队位次；任务已开始或已结束传 null
         * @return 一次性读取各 volatile 字段生成的状态快照
         */
        State state(Integer ahead) {
            // 先固定 phase，避免后续判断与输出之间相位被编码线程改动而不一致。
            String currentPhase = phase;
            // 仅 ready 才给出播放列表地址；continues 由 copy 窗口是否受限决定；未启动则用当前时间估算等待时长。
            return new State(id, currentPhase, quality, startMs, copyDurationSeconds > 0, "ready".equals(currentPhase)
                    ? "/api/media/" + mediaId + "/compatible/" + id + "/" + PLAYLIST : null, error,
                    "queued".equals(currentPhase) ? ahead : null,
                    Math.max(0, (startedAt == 0 ? System.currentTimeMillis() : startedAt) - createdAt), encoder, reason);
        }
    }
}
