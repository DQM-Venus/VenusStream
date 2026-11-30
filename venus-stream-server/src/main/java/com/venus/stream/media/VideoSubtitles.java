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

@Service
class VideoSubtitles {
    private static final Logger LOG = LoggerFactory.getLogger(VideoSubtitles.class);
    private static final Set<String> TEXT_CODECS = Set.of("subrip", "ass", "ssa", "webvtt", "mov_text", "text");
    private static final int WINDOW_SECONDS = 60;
    private static final int LEAD_IN_SECONDS = 45;
    private static final int CACHE_WINDOWS = 24;
    private final LinkedHashMap<Window, List<CaptionParser.Cue>> recent = new LinkedHashMap<>(24, .75f, true);
    private final Semaphore readers = new Semaphore(2);
    private final VenusProperties settings;

    VideoSubtitles(VenusProperties settings) {
        this.settings = settings;
    }

    List<CaptionParser.Cue> cues(MediaItem item, LibraryFiles.MediaFile file, int stream, int window) {
        long start = (long) window * WINDOW_SECONDS;
        var metadata = item.metadata();
        if (window < 0 || start > Integer.MAX_VALUE || (metadata != null && metadata.durationSeconds() != null
                && window > 0 && start >= metadata.durationSeconds())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "字幕时间段超出影片范围。");
        }
        var track = metadata == null || metadata.subtitleTracks() == null ? null : metadata.subtitleTracks().stream()
                .filter(candidate -> candidate.streamIndex() != null && candidate.streamIndex() == stream)
                .findFirst().orElse(null);
        if (track == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到此内嵌字幕。");
        if (track.codec() == null || !TEXT_CODECS.contains(track.codec())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "此字幕格式可使用外部播放器查看。");
        }
        var key = new Window(item.id(), item.modifiedAt(), file.size(), stream, window);
        synchronized (recent) {
            var cached = recent.get(key);
            if (cached != null) return cached;
        }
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

    private List<CaptionParser.Cue> extract(Path file, int stream, long start) throws IOException, InterruptedException {
        Path output = Files.createTempFile(settings.dataDir().toAbsolutePath(), "video-caption-", ".vtt");
        Process process = null;
        try {
            // 保留原片时间戳，提前读取可能横跨区间起点的字幕。
            process = new ProcessBuilder(settings.ffmpeg(), "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-y", "-protocol_whitelist", "file", "-copyts", "-start_at_zero", "-ss",
                    Long.toString(Math.max(0, start - LEAD_IN_SECONDS)), "-nofind_stream_info", "-discard:v", "all",
                    "-discard:a", "all", "-i", file.toString(), "-map", "0:" + stream,
                    "-to", Long.toString(start + WINDOW_SECONDS + 5), "-c:s", "webvtt", "-f", "webvtt",
                    "-fs", Integer.toString(CaptionParser.MAX_BYTES + 1), output.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            if (!process.waitFor(30, TimeUnit.SECONDS)) throw new IOException("字幕提取超时。");
            if (process.exitValue() != 0) throw new IOException("FFmpeg 无法读取字幕轨。");
            return CaptionParser.parseVideoWindow(CaptionParser.readText(output));
        } finally {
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

    private record Window(String mediaId, long modified, long size, int stream, int number) {
    }
}
