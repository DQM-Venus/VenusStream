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

@RestController
class ThumbnailController {

    private static final List<String> EXTENSIONS = List.of("jpg", "jpeg", "png", "webp");
    private static final Logger LOG = LoggerFactory.getLogger(ThumbnailController.class);
    private static final long MAX_LOCAL_ART = 12L << 20;

    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(48));
    private final Set<Path> pending = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<Path, Long> failures = new ConcurrentHashMap<>();
    private final MediaIndex media;
    private final LibraryFiles files;
    private final VenusProperties properties;
    private final Path cache;

    ThumbnailController(MediaIndex media, LibraryFiles files, VenusProperties properties)
            throws IOException {
        this.media = media;
        this.files = files;
        this.properties = properties;
        this.cache = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize().resolve("thumbnails"));
    }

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
            Optional<Path> art = findArt(path.getParent(), List.of(title, title + "-thumb", title + "-poster"));
            if (art.isPresent()) {
                return image(art.get());
            }
            var metadata = item.get().metadata();
            Integer cover = metadata == null ? null : metadata.videoCoverStreamIndex();
            String version = digest(path + "|" + file.size() + "|" + Files.getLastModifiedTime(path) + "|2|" + cover);
            Path target = cache.resolve(id + "-" + version + ".jpg");
            Double duration = metadata == null ? null : metadata.durationSeconds();
            double seek = duration == null ? 3 : Math.min(duration * .10, 30);
            return enqueue(target, id, part -> (cover != null && render(path, part, 0, "0:" + cover, "480:270"))
                    || render(path, part, seek, "0:V:0", "480:270")
                    || (seek > 2 && render(path, part, 2, "0:V:0", "480:270"))
                    || render(path, part, 0, "0:V:0", "480:270"));
        } catch (IOException | java.util.NoSuchElementException exception) {
            return missing();
        }
    }

    private ResponseEntity<?> enqueue(Path target, String prefix, Renderer renderer) {
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            return image(target);
        }
        long now = System.currentTimeMillis();
        failures.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (failures.containsKey(target)) return missing();
        if (pending.add(target)) {
            try {
                worker.execute(() -> generate(target, prefix, renderer));
            } catch (RejectedExecutionException exception) {
                pending.remove(target);
                return waitFor(HttpStatus.SERVICE_UNAVAILABLE, "5");
            }
        }
        return waitFor(HttpStatus.ACCEPTED, "2");
    }

    private Optional<Path> findArt(Path directory, List<String> names) throws IOException {
        for (String name : names) {
            for (String extension : EXTENSIONS) {
                Path candidate = directory.resolve(name + "." + extension);
                if (Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                        && candidate.equals(candidate.toRealPath())
                        && Files.size(candidate) > 0 && Files.size(candidate) <= MAX_LOCAL_ART && matchesImage(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    private boolean matchesImage(Path image) throws IOException {
        try (var input = Files.newInputStream(image)) {
            byte[] prefix = input.readNBytes(12);
            String name = image.getFileName().toString().toLowerCase(Locale.ROOT);
            if (prefix.length < 12) {
                return false;
            }
            if (name.endsWith(".png")) {
                return prefix[0] == (byte) 0x89 && prefix[1] == 'P' && prefix[2] == 'N' && prefix[3] == 'G';
            }
            if (name.endsWith(".webp")) {
                return prefix[0] == 'R' && prefix[1] == 'I' && prefix[2] == 'F' && prefix[3] == 'F'
                        && prefix[8] == 'W' && prefix[9] == 'E' && prefix[10] == 'B' && prefix[11] == 'P';
            }
            return prefix[0] == (byte) 0xff && prefix[1] == (byte) 0xd8 && prefix[2] == (byte) 0xff;
        }
    }

    private void generate(Path target, String prefix, Renderer renderer) {
        Path part = null;
        try {
            part = Files.createTempFile(cache, "extract-", ".jpg");
            if (!renderer.render(part)) {
                throw new IOException("无法生成缩略图。");
            }
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var entries = Files.newDirectoryStream(cache, prefix + "-*.jpg")) {
                for (Path obsolete : entries) {
                    if (!obsolete.equals(target)) {
                        Files.deleteIfExists(obsolete);
                    }
                }
            }
        } catch (IOException exception) {
            LOG.warn("影片 {} 的缩略图生成失败：{}", prefix, exception.getMessage());
            failures.put(target, System.currentTimeMillis() + Duration.ofMinutes(5).toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } finally {
            if (part != null) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException ignored) {
                    // 缓存临时文件会在后续处理时再尝试清理。
                }
            }
            pending.remove(target);
        }
    }

    private boolean render(Path source, Path part, double seek, String stream, String dimensions)
            throws IOException, InterruptedException {
        Files.deleteIfExists(part);
        List<String> command = new ArrayList<>(List.of(properties.ffmpeg(), "-nostdin", "-v", "error", "-y",
                "-protocol_whitelist", "file", "-threads", "1", "-filter_threads", "1"));
        if (seek > 0) {
            command.addAll(List.of("-ss", String.format(Locale.ROOT, "%.3f", seek)));
        }
        command.addAll(List.of("-i", source.toString(), "-map", stream, "-frames:v", "1",
                "-vf", "scale=" + dimensions + ":force_original_aspect_ratio=decrease:force_divisible_by=2",
                "-threads", "1", "-q:v", "4", part.toString()));
        Process process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
                    && Files.isRegularFile(part) && Files.size(part) > 0;
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    private ResponseEntity<?> image(Path file) {
        return image(file, privateCache());
    }

    private static CacheControl privateCache() {
        return CacheControl.maxAge(Duration.ofMinutes(1)).cachePrivate();
    }

    private ResponseEntity<?> image(Path file, CacheControl caching) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        MediaType contentType = name.endsWith(".png") ? MediaType.IMAGE_PNG
                : name.endsWith(".webp") ? MediaType.parseMediaType("image/webp") : MediaType.IMAGE_JPEG;
        return ResponseEntity.ok().cacheControl(caching)
                .contentType(contentType).body(new FileSystemResource(file));
    }

    @FunctionalInterface
    private interface Renderer {
        boolean render(Path target) throws IOException, InterruptedException;
    }

    private static ResponseEntity<?> waitFor(HttpStatus status, String seconds) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.RETRY_AFTER, seconds).build();
    }

    private static ResponseEntity<?> missing() {
        return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法计算预览缓存版本。", exception);
        }
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
