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

@Service
class CompatiblePlayback {
    private static final Logger LOG = LoggerFactory.getLogger(CompatiblePlayback.class);
    private static final Duration IDLE = Duration.ofMinutes(15);
    private static final long CACHE_LIMIT = 8L << 30;
    private static final long WRITE_MARGIN = 64L << 20;
    private static final long COPY_WINDOW_BYTES = 1536L << 20;
    private static final String PLAYLIST = "index.m3u8";
    private static final Set<String> COPYABLE_VIDEO = Set.of("h264", "hevc", "av1");
    private static final Set<String> CUDA_DECODABLE_VIDEO = Set.of("h264", "hevc", "av1", "vp8", "vp9", "mpeg2video");
    private final ThreadPoolExecutor encoder = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4));
    private final java.util.concurrent.ScheduledExecutorService cleaner = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Path cache;
    private final VenusProperties settings;
    private final MediaIndex index;
    private final LibraryFiles library;
    private final MediaProbe probe;

    CompatiblePlayback(VenusProperties settings, MediaIndex index, LibraryFiles library, MediaProbe probe)
            throws IOException {
        this.settings = settings;
        this.index = index;
        this.library = library;
        this.probe = probe;
        cache = Files.createDirectories(settings.dataDir().toAbsolutePath().normalize().resolve("compatible-video"));
        try (var previous = Files.newDirectoryStream(cache)) {
            for (Path directory : previous) {
                if (directory.getFileName().toString().matches("[a-f0-9\\-]{36}")) removeDirectory(directory);
            }
        }
        cleaner.scheduleWithFixedDelay(this::reap, 15, 15, TimeUnit.SECONDS);
    }

    State create(String mediaId, String owner, Start input) {
        if (input == null || (!"audio".equals(input.quality()) && !"remux".equals(input.quality()) && !"compatible".equals(input.quality())
                && !"economy".equals(input.quality()))
                || input.positionMs() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "兼容播放选项无效。");
        }
        var item = index.find(mediaId).filter(media -> "video".equals(media.kind())).orElseThrow(CompatiblePlayback::missing);
        try {
            var file = library.find(index.findPath(mediaId).orElseThrow(CompatiblePlayback::missing))
                    .orElseThrow(CompatiblePlayback::missing);
            var metadata = item.metadata();
            if (metadata == null || metadata.probeRevision() != MediaMetadata.PROBE_REVISION) {
                metadata = probe.read(file.path(), file.mimeType());
            }
            if (input.positionMs() > 0 && metadata.durationSeconds() != null
                    && input.positionMs() >= metadata.durationSeconds() * 1000) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "播放位置超出了影片时长。");
            }
            var audioTracks = metadata.audioTracks();
            var audio = audioTracks.stream().filter(track -> track.streamIndex() != null
                    && track.streamIndex().equals(input.audioStream())).findFirst().orElse(null);
            if (input.audioStream() != null && audio == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "所选音轨已不可用。");
            }
            if (audio == null) {
                audio = audioTracks.stream().filter(MediaMetadata.Track::defaultTrack).findFirst()
                        .orElse(audioTracks.isEmpty() ? null : audioTracks.getFirst());
            }
            boolean audioOnly = "audio".equals(input.quality());
            boolean remux = "remux".equals(input.quality());
            String videoCodec = metadata.videoCodec();
            if (audioOnly && (audio == null || videoCodec == null || !COPYABLE_VIDEO.contains(videoCodec))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此影片无法仅转换音轨。");
            }
            if (remux && (videoCodec == null || !COPYABLE_VIDEO.contains(videoCodec)
                    || audio != null && !"aac".equals(audio.codec()))) {
                throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此影片无法同时保留原视频和音轨。");
            }
            if (cacheBytes() >= CACHE_LIMIT - WRITE_MARGIN) {
                throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "兼容播放缓存已满，请关闭其他播放会话。");
            }
            String id = UUID.randomUUID().toString();
            String quality = input.quality();
            if (!input.keepsQuality() && "compatible".equals(quality)) {
                if (input.copyVideo() && canCopy(metadata, input.positionMs())) quality = "audio";
                else if (hdr(metadata)) quality = "economy";
            }
            var session = new Session(id, mediaId, owner, input, audio, metadata, quality, cache.resolve(id), item.sizeBytes());
            if ("compatible".equals(input.quality()) && "economy".equals(quality)) {
                session.reason = "HDR 影片使用流畅档完成色调映射。";
            }
            Files.createDirectory(session.directory);
            sessions.put(id, session);
            try {
                var task = new EncoderTask(session, file.path());
                session.task = task;
                encoder.execute(task);
            } catch (RejectedExecutionException exception) {
                sessions.remove(id);
                removeDirectory(session.directory);
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "兼容播放队列已满，请稍后重试。");
            }
            return state(session);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "影片或兼容播放缓存不可读。");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "影片探测已中断。");
        }
    }

    private static boolean copiesVideo(String quality) {
        return "audio".equals(quality) || "remux".equals(quality);
    }

    private static boolean canCopy(MediaMetadata metadata, long position) {
        return position == 0 && "h264".equals(metadata.videoCodec()) && "yuv420p".equals(metadata.pixelFormat())
                && metadata.width() != null && metadata.height() != null
                && Math.max(metadata.width(), metadata.height()) <= 1920
                && Math.min(metadata.width(), metadata.height()) <= 1080
                && metadata.frameRate() != null && metadata.frameRate() <= 60
                && metadata.bitrate() != null && metadata.bitrate() <= 8_000_000;
    }

    private static boolean hdr(MediaMetadata metadata) {
        return "smpte2084".equals(metadata.colorTransfer()) || "arib-std-b67".equals(metadata.colorTransfer());
    }

    State status(String mediaId, String owner, String id) {
        return state(require(mediaId, owner, id));
    }

    private State state(Session session) {
        int ahead = encoder.getActiveCount();
        for (Runnable task : encoder.getQueue()) {
            if (task == session.task) return session.state(ahead);
            ahead++;
        }
        return session.state(null);
    }

    Path asset(String mediaId, String owner, String id, String name) {
        if (!PLAYLIST.equals(name) && !"init.mp4".equals(name) && !name.matches("segment-[0-9]{6}\\.(ts|m4s)")) throw missing();
        var session = require(mediaId, owner, id);
        Path result = session.directory.resolve(name);
        if (!Files.isRegularFile(result, LinkOption.NOFOLLOW_LINKS)) throw missing();
        return result;
    }

    void cancel(String mediaId, String owner, String id) {
        var session = sessions.get(id);
        if (session != null && session.mediaId.equals(mediaId) && session.owner.equals(owner)) cancel(session);
    }

    private Session require(String mediaId, String owner, String id) {
        var session = sessions.get(id);
        if (session == null || session.cancelled || !session.mediaId.equals(mediaId) || !session.owner.equals(owner)) {
            throw missing();
        }
        session.touched = System.currentTimeMillis();
        return session;
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到影片或兼容播放会话。");
    }

    private void cancel(Session session) {
        session.cancelled = true;
        if (session.task != null && encoder.remove(session.task)) session.done = true;
        var process = session.process;
        if (process != null) process.destroyForcibly();
    }

    private void reap() {
        long expiry = System.currentTimeMillis() - IDLE.toMillis();
        for (var session : sessions.values()) {
            if (session.touched < expiry) cancel(session);
            if (session.cancelled && session.done && removeDirectory(session.directory)) sessions.remove(session.id, session);
        }
    }

    private long cacheBytes() throws IOException {
        long total = 0;
        try (var paths = Files.walk(cache)) {
            for (var next = paths.iterator(); next.hasNext();) {
                Path file = next.next();
                try {
                    if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) total += Files.size(file);
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // FFmpeg 会原子替换刚写完的分片。
                }
            }
        } catch (java.io.UncheckedIOException exception) {
            if (!(exception.getCause() instanceof java.nio.file.NoSuchFileException)) throw exception.getCause();
        }
        return total;
    }

    private boolean removeDirectory(Path directory) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return true;
        try (var parts = Files.newDirectoryStream(directory)) {
            for (Path part : parts) Files.deleteIfExists(part);
        } catch (IOException exception) {
            return false;
        }
        try {
            Files.deleteIfExists(directory);
            return true;
        } catch (IOException exception) {
            return false;
        }
    }

    private void clearAttempt(Session session) throws IOException {
        try (var parts = Files.newDirectoryStream(session.directory)) {
            for (Path part : parts) Files.deleteIfExists(part);
        }
    }

    private final class EncoderTask implements Runnable {
        private final Session session;
        private final Path source;

        EncoderTask(Session session, Path source) {
            this.session = session;
            this.source = source;
        }

        @Override
        public void run() {
            try {
                session.phase = "encoding";
                session.startedAt = System.currentTimeMillis();
                boolean preserveVideo = copiesVideo(session.input.quality());
                if (preserveVideo) {
                    Long start = probe.keyframeBefore(source, session.input.positionMs());
                    if (start == null) {
                        session.error = "无法定位可保留原画的关键帧。";
                        session.phase = "failed";
                        return;
                    }
                    session.startMs = start;
                    var duration = session.metadata.durationSeconds();
                    if (duration != null && session.sourceBytes > COPY_WINDOW_BYTES) {
                        double bytesPerSecond = session.sourceBytes / duration;
                        var bitrate = session.metadata.bitrate();
                        if (bitrate != null) bytesPerSecond = Math.max(bytesPerSecond, bitrate / 8.0);
                        int seconds = (int) Math.max(15, Math.min(360, COPY_WINDOW_BYTES / bytesPerSecond));
                        if (start / 1000.0 + seconds + 1 < duration) session.copyDurationSeconds = seconds;
                    }
                }
                boolean hardware = !copiesVideo(session.quality) && !hdr(session.metadata);
                if (session.cancelled || encode(session, source, hardware)) return;
                if (!session.cancelled && !preserveVideo
                        && (hardware || !session.input.keepsQuality() && !"economy".equals(session.quality))
                        && !"ready".equals(session.phase)) {
                    clearAttempt(session);
                    if (!session.input.keepsQuality()) session.quality = "economy";
                    if (session.reason == null) session.reason = "上一处理方式失败，正在尝试软件转码。";
                    if (encode(session, source, false)) return;
                }
                if (!session.cancelled) {
                    session.error = "无法生成兼容视频，请试试其他音轨或使用外部播放器。";
                    session.phase = "failed";
                }
            } catch (IOException exception) {
                if (!session.cancelled) {
                    session.error = "兼容播放缓存或编码器不可用。";
                    session.phase = "failed";
                    LOG.warn("影片 {} 的兼容播放失败：{}", session.mediaId, exception.getMessage());
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                session.done = true;
                if (session.cancelled && removeDirectory(session.directory)) sessions.remove(session.id, session);
            }
        }
    }

    private boolean encode(Session session, Path source, boolean hardware) throws IOException, InterruptedException {
        if (session.cancelled) return false;
        session.encoder = copiesVideo(session.quality) ? "copy" : hardware ? "nvenc" : "libx264";
        Path log = session.directory.resolve("ffmpeg.log");
        var process = new ProcessBuilder(command(session, source, hardware)).directory(session.directory.toFile())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(log.toFile()).start();
        session.process = process;
        try {
            long check = 0;
            long fileChanged = System.nanoTime();
            long lastPlaylist = 0;
            while (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
                if (session.cancelled) return false;
                Path playlist = session.directory.resolve(PLAYLIST);
                if (Files.isRegularFile(playlist)) {
                    session.phase = "ready";
                    long stamp = Files.getLastModifiedTime(playlist).toMillis();
                    if (stamp != lastPlaylist) {
                        lastPlaylist = stamp;
                        fileChanged = System.nanoTime();
                    }
                }
                if (System.nanoTime() - fileChanged > TimeUnit.SECONDS.toNanos(75)) {
                    LOG.warn("影片 {} 的兼容编码等待分片超时。", session.mediaId);
                    return false;
                }
                if (System.nanoTime() - check > TimeUnit.SECONDS.toNanos(1)) {
                    check = System.nanoTime();
                    if (cacheBytes() >= CACHE_LIMIT - WRITE_MARGIN) {
                        session.reason = "兼容播放缓存已达到容量上限。";
                        LOG.warn("兼容播放缓存已达到容量上限。");
                        return false;
                    }
                }
            }
            if (process.exitValue() == 0 && Files.isRegularFile(session.directory.resolve(PLAYLIST))) {
                session.phase = "ready";
                return true;
            }
            if (!session.cancelled) {
                try (var input = Files.newInputStream(log)) {
                    var detail = new String(input.readNBytes(1600), java.nio.charset.StandardCharsets.UTF_8).strip();
                    LOG.warn("影片 {} 的兼容编码失败（{}）：{}", session.mediaId, process.exitValue(), detail);
                }
            }
            return false;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
            session.process = null;
        }
    }

    private List<String> command(Session session, Path source, boolean hardware) {
        boolean copy = copiesVideo(session.quality);
        boolean economy = "economy".equals(session.quality);
        // ProRes 等素材用 CPU 解码，仍可由 NVENC 编码兼容流。
        String codec = session.metadata.videoCodec();
        boolean hardwareDecode = hardware && codec != null && CUDA_DECODABLE_VIDEO.contains(codec);
        var args = new ArrayList<>(List.of(settings.ffmpeg(), "-nostdin", "-hide_banner", "-loglevel", "error",
                "-y", "-protocol_whitelist", "file", "-threads", "4", "-filter_threads", "2"));
        if (hardwareDecode) args.addAll(List.of("-hwaccel", "cuda", "-hwaccel_output_format", "cuda"));
        if (session.startMs > 0) {
            // 向关键帧后取一毫秒，避免时间戳舍入让 FFmpeg 退到前一个关键帧。
            long seekMs = copy ? session.startMs + 1 : session.startMs;
            args.addAll(List.of("-ss", String.format(Locale.ROOT, "%.3f", seekMs / 1000.0)));
            if (copy) args.add("-noaccurate_seek");
        }
        args.addAll(List.of("-i", source.toString(), "-map", "0:V:0"));
        if (session.audio != null) {
            args.addAll(List.of("-map", session.audio.streamIndex() == null ? "0:a:0" : "0:" + session.audio.streamIndex()));
        }
        if (copy) {
            args.addAll(List.of("-c:v", "copy"));
            if ("hevc".equals(session.metadata.videoCodec())) args.addAll(List.of("-tag:v", "hvc1"));
            if (session.copyDurationSeconds > 0) args.addAll(List.of("-t", Integer.toString(session.copyDurationSeconds)));
        } else {
            int maximumFps = economy ? 30 : 60;
            int width = economy ? 1280 : 1920;
            int height = economy ? 720 : 1080;
            var fps = session.metadata.frameRate();
            String filter = fps == null || fps > maximumFps ? "fps=" + maximumFps + "," : "";
            if (hdr(session.metadata)) {
                filter += "zscale=transfer=linear:npl=100,format=gbrpf32le,tonemap=tonemap=hable,"
                        + "zscale=primaries=bt709:transfer=bt709:matrix=bt709:range=limited,";
            }
            filter += (hardwareDecode ? "scale_cuda" : "scale") + "='min(iw," + width + ")':'min(ih," + height
                    + ")':force_original_aspect_ratio=decrease:force_divisible_by=2"
                    + (hardwareDecode ? ":format=nv12" : ",format=yuv420p");
            args.addAll(List.of("-vf", filter, "-c:v", hardware ? "h264_nvenc" : "libx264",
                    "-preset", hardware ? "p4" : "veryfast", "-profile:v", "high", "-b:v", economy ? "3M" : "6M",
                    "-maxrate", economy ? "4M" : "8M", "-bufsize", economy ? "6M" : "12M",
                    "-threads", "4", "-g", Integer.toString(maximumFps * 4),
                    "-force_key_frames", "expr:gte(t,n_forced*4)"));
        }
        if ("remux".equals(session.quality)) args.addAll(List.of("-c:a", "copy"));
        else args.addAll(List.of("-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "160k"));
        args.addAll(List.of("-sn", "-dn", "-f", "hls", "-hls_time", "4", "-hls_playlist_type", "event",
                "-hls_flags", "independent_segments+temp_file"));
        if (copy) {
            args.addAll(List.of("-hls_segment_type", "fmp4", "-hls_fmp4_init_filename", "init.mp4",
                    "-hls_segment_filename", "segment-%06d.m4s"));
        } else {
            args.addAll(List.of("-hls_segment_filename", "segment-%06d.ts"));
        }
        args.add(PLAYLIST);
        return args;
    }

    @PreDestroy
    void shutdown() {
        cleaner.shutdownNow();
        sessions.values().forEach(this::cancel);
        encoder.shutdownNow();
    }

    record Start(String quality, long positionMs, Integer audioStream, boolean copyVideo, Boolean keepQuality) {
        boolean keepsQuality() {
            return Boolean.TRUE.equals(keepQuality);
        }
    }

    record State(String id, String phase, String quality, long startMs, boolean continues, String playlistUrl, String error,
                 Integer ahead, long queueWaitMs, String encoder, String reason) {
    }

    private static final class Session {
        final String id;
        final String mediaId;
        final String owner;
        final Start input;
        final MediaMetadata.Track audio;
        final MediaMetadata metadata;
        final Path directory;
        final long sourceBytes;
        final long createdAt = System.currentTimeMillis();
        volatile long startedAt;
        volatile String encoder;
        volatile String reason;
        volatile long startMs;
        volatile int copyDurationSeconds;
        volatile long touched = System.currentTimeMillis();
        volatile String phase = "queued";
        volatile String quality;
        volatile String error;
        volatile Process process;
        volatile Runnable task;
        volatile boolean cancelled;
        volatile boolean done;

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
            this.startMs = input.positionMs();
        }

        State state(Integer ahead) {
            String currentPhase = phase;
            return new State(id, currentPhase, quality, startMs, copyDurationSeconds > 0, "ready".equals(currentPhase)
                    ? "/api/media/" + mediaId + "/compatible/" + id + "/" + PLAYLIST : null, error,
                    "queued".equals(currentPhase) ? ahead : null,
                    Math.max(0, (startedAt == 0 ? System.currentTimeMillis() : startedAt) - createdAt), encoder, reason);
        }
    }
}
