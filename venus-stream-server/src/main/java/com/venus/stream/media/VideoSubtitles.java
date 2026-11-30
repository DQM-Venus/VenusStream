package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 按时间窗口抽取视频内嵌字幕轨、转码为 WebVTT 并解析成 {@link CaptionParser.Cue} 列表，供播放器分段加载。
 *
 * <p>架构位置：媒体服务层的 {@code @Service}，由视频播放接口调用。以 {@link MediaItem} 的探测元数据校验字幕轨、
 * 以 {@link LibraryFiles.MediaFile} 定位已通过目录穿越校验的磁盘文件，借 {@link VenusProperties} 取得 ffmpeg
 * 可执行文件与 dataDir（临时文件落点），最终由 {@link CaptionParser} 把 FFmpeg 输出解析成前端网页与 Android 端
 * 共用的字幕数据结构。
 *
 * <p>核心取舍是 60 秒分窗：调用方按 {@code window} 序号请求 [window*60, (window+1)*60) 秒，而非一次返回整部影片
 * 的字幕；这样拖动进度条时只拉取当前窗口，避免把数万条 cue 一次性读入内存与响应体，也让两端的时间轴请求契约
 * 保持一致。因字幕可能横跨窗口边界，读取时向前回看 LEAD_IN_SECONDS 秒并用 -copyts/-start_at_zero 保留原片
 * 时间戳，解析后由 CaptionParser 统一过滤。
 *
 * <p>约束：仅处理 TEXT_CODECS 内的文本字幕，位图字幕无法转 WebVTT 故以 422 明确拒绝；单窗口输出字节上限复用
 * CaptionParser.MAX_BYTES 防内存膨胀；容量为 2 的 {@link Semaphore} 限制并发 FFmpeg 进程数，LRU 缓存 recent
 * 复用热点窗口；进程设 30 秒超时并强制销毁、删除临时文件。之所以「拒绝而非降级」：内嵌字幕抽取失败时返回
 * 错位或半截字幕，比明确报错更误导用户。
 */
@Service
class VideoSubtitles {
    /** 记录字幕抽取失败，仅打印警告而把细节转成 422 返回，避免把磁盘/进程错误原文暴露给客户端。 */
    private static final Logger LOG = LoggerFactory.getLogger(VideoSubtitles.class);
    /** 可由 FFmpeg 直接转成 WebVTT 的文本字幕编解码器白名单；位图字幕（如 dvd_subtitle）不在其中。 */
    private static final Set<String> TEXT_CODECS = Set.of("subrip", "ass", "ssa", "webvtt", "mov_text", "text");
    /** 单个时间窗口长度，单位秒；与前端/Android 的 window 序号换算契约一致。 */
    private static final int WINDOW_SECONDS = 60;
    /** 为接住横跨窗口起点的字幕而提前读取的秒数；需小于 WINDOW_SECONDS，取 45 秒覆盖常见长对白。 */
    private static final int LEAD_IN_SECONDS = 45;
    /** LRU 缓存保留的窗口结果个数上限，限制常驻内存；24 窗约覆盖 24 分钟的字幕。 */
    private static final int CACHE_WINDOWS = 24;
    /** 窗口字幕结果缓存：按访问顺序（accessOrder=true）淘汰最久未用项，键含文件状态以防读到旧字幕。 */
    private final LinkedHashMap<Window, List<CaptionParser.Cue>> recent = new LinkedHashMap<>(24, .75f, true);
    /** 限制同时运行的 FFmpeg 抽取进程为 2 个，避免并发拖拽进度条时拉起大量外部进程拖垮主机。 */
    private final Semaphore readers = new Semaphore(2);
    /** 全局只读配置，提供 ffmpeg 路径与 dataDir 临时目录。 */
    private final VenusProperties settings;

    /**
     * 构造注入全局配置。
     * @param settings 提供 ffmpeg 可执行路径与临时文件目录的配置对象，由 Spring 注入且非 null。
     */
    VideoSubtitles(VenusProperties settings) {
        this.settings = settings;
    }

    /**
     * 取指定影片、指定内嵌字幕轨在指定 60 秒窗口内的字幕 cue，命中缓存则直接返回。
     *
     * <p>包级私有方法，由视频播放接口调用。先做窗口与轨道合法性校验，再查 LRU 缓存，未命中则在信号量许可下
     * 调用 {@code extract} 用 FFmpeg 抽取并回填缓存；任何失败都转成语义化的 ResponseStatusException。
     *
     * @param item 媒体条目，提供 id、modifiedAt 与探测元数据（时长、字幕轨列表）；不可为 null。
     * @param file 已通过 {@link LibraryFiles} 校验的媒体文件，提供 path 与 size，参与缓存键构成；不可为 null。
     * @param stream FFmpeg 使用的字幕流索引（对应 {@code -map 0:stream}），必须命中元数据中的某条字幕轨。
     * @param window 时间窗口序号，从 0 开始，每窗 WINDOW_SECONDS 秒；必须非负且不超出影片时长。
     * @return 该窗口的字幕 cue 列表，按开始时间升序；空列表表示此窗口无有效字幕。
     * @throws ResponseStatusException 400：window 为负或越过片尾；404：找不到 stream 对应的字幕轨；
     *         422：字幕为位图/非文本格式或 FFmpeg 抽取失败；503：并发抽取已满或线程被中断。
     */
    List<CaptionParser.Cue> cues(MediaItem item, LibraryFiles.MediaFile file, int stream, int window) {
        // 窗口序号换算成该窗起点秒数；用 long 计算避免大 window 乘以 60 时发生整型溢出。
        long start = (long) window * WINDOW_SECONDS;
        var metadata = item.metadata();
        // 拒绝负窗口、超出 int 范围的起点，以及已知时长下越过片尾的窗口，防止把 FFmpeg 拉到无效区间。
        if (window < 0 || start > Integer.MAX_VALUE || (metadata != null && metadata.durationSeconds() != null
                && window > 0 && start >= metadata.durationSeconds())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "字幕时间段超出影片范围。");
        }
        // 字幕流索引校验：只在探测元数据里查 streamIndex 与入参 stream 相等的轨道，拒绝客户端任意
        // 指定流号去读取非字幕流（如音频、视频轨），这是防越权读取的关键一步。
        var track = metadata == null || metadata.subtitleTracks() == null ? null : metadata.subtitleTracks().stream()
                .filter(candidate -> candidate.streamIndex() != null && candidate.streamIndex() == stream)
                .findFirst().orElse(null);
        if (track == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到此内嵌字幕。");
        // 仅文本字幕可由 FFmpeg 转成 WebVTT；位图字幕无法可靠转换，明确拒绝而非返回空白，避免误导用户。
        if (track.codec() == null || !TEXT_CODECS.contains(track.codec())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此字幕格式可使用外部播放器查看。");
        }
        // 缓存键纳入 modifiedAt 与 size：文件一旦被替换或重写，键即失效，避免返回旧文件残留的字幕。
        var key = new Window(item.id(), item.modifiedAt(), file.size(), stream, window);
        synchronized (recent) {
            var cached = recent.get(key);
            if (cached != null) return cached;
        }
        // 用 tryAcquire 而非阻塞 acquire：并发已满时立即返回 503，让客户端稍后重试而非堆积等待线程。
        if (!readers.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "字幕读取繁忙，请稍后重试。");
        }
        try {
            var result = extract(file.path(), stream, start);
            synchronized (recent) {
                recent.put(key, result);
                if (recent.size() > CACHE_WINDOWS) recent.pollFirstEntry();
            }
            return result;
        } catch (IOException exception) {
            LOG.warn("影片 {} 的内嵌字幕 {} 读取失败：{}", item.id(), stream, exception.getMessage());
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "内嵌字幕无法读取。");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "字幕读取已中断。");
        } finally {
            readers.release();
        }
    }

    /**
     * 调用 FFmpeg 把指定字幕轨在目标时间区间转码为 WebVTT 临时文件并解析成 cue 列表。
     *
     * <p>复杂私有方法：进程参数、超时、临时文件与解析集中在此。临时文件落在 dataDir 而非系统临时目录，
     * 保证与媒体库同卷、可写且受统一配额约束；无论成功或失败都在 finally 中销毁进程并删除临时文件。
     *
     * @param file 视频文件真实路径，已由 {@link LibraryFiles} 校验落在媒体库内。
     * @param stream 字幕流索引，用于 {@code -map 0:stream}；调用前已通过 cues 的元数据校验。
     * @param start 本窗口起点秒数；实际读取从 max(0, start-LEAD_IN_SECONDS) 到 start+WINDOW_SECONDS+5。
     * @return 解析并按开始时间排序后的 cue 列表。
     * @throws IOException 临时文件读写失败、FFmpeg 超时/非零退出、或字幕超出大小/条数限制时抛出。
     * @throws InterruptedException 等待 FFmpeg 进程时被中断；中断状态会被恢复后向上传递。
     */
    private List<CaptionParser.Cue> extract(Path file, int stream, long start) throws IOException, InterruptedException {
        // 临时 .vtt 输出放在 dataDir：与媒体库同卷、便于统一清理，固定前缀也便于排查残留文件。
        Path output = Files.createTempFile(settings.dataDir().toAbsolutePath(), "video-caption-", ".vtt");
        Process process = null;
        try {
            // 保留原片时间戳，提前读取可能横跨区间起点的字幕。
            // -copyts/-start_at_zero 保留原始时间戳、不重排时间轴；-ss 回看 LEAD_IN_SECONDS 秒接住跨窗
            // 字幕，-to 多留 5 秒冗余；-discard:v/a 丢弃视频音频只取字幕以减少解码开销；
            // -c:s/-f webvtt 把任意文本字幕统一转成 WebVTT，交 CaptionParser 用同一套状态机解析。
            process = new ProcessBuilder(settings.ffmpeg(), "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-y", "-protocol_whitelist", "file", "-copyts", "-start_at_zero", "-ss",
                    Long.toString(Math.max(0, start - LEAD_IN_SECONDS)), "-nofind_stream_info", "-discard:v", "all",
                    "-discard:a", "all", "-i", file.toString(), "-map", "0:" + stream,
                    "-to", Long.toString(start + WINDOW_SECONDS + 5), "-c:s", "webvtt", "-f", "webvtt",
                    "-fs", Integer.toString(CaptionParser.MAX_BYTES + 1), output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            // 进程超时：FFmpeg 最多等 30 秒，超时即视为失败；否则损坏文件或慢盘会长期占用信号量许可。
            if (!process.waitFor(30, TimeUnit.SECONDS)) throw new IOException("字幕提取超时。");
            if (process.exitValue() != 0) throw new IOException("FFmpeg 无法读取字幕轨。");
            // -fs 把输出限制在 MAX_BYTES+1 字节；readText 读回后由 parseVideoWindow 统一校验大小并解析。
            return CaptionParser.parseVideoWindow(CaptionParser.readText(output));
        } finally {
            // 收尾：强制结束仍存活的进程（最多再等 2 秒），并删除临时 .vtt，避免僵尸进程与临时文件堆积。
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
            Files.deleteIfExists(output);
        }
    }

    /**
     * LRU 缓存键：由媒体 id、文件修改时间、文件大小、字幕流索引与窗口序号共同构成。
     * 纳入 modified/size 是为了在文件被替换或改写后自动失效旧缓存；number 即 window 序号。
     */
    private record Window(String mediaId, long modified, long size, int stream, int number) {
    }
}
