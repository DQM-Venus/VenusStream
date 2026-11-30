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

@Service
class LibraryScan {

    private static final Logger LOG = LoggerFactory.getLogger(LibraryScan.class);

    private final VenusProperties properties;
    private final LibraryFiles files;
    private final MediaIndex index;
    private final MediaProbe probe;
    private final FolderIndex folders;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService observer = Executors.newSingleThreadExecutor();
    private volatile WatchService watcher;
    private volatile WatchKey rootWatch;
    private final Set<Path> pending = new LinkedHashSet<>();
    private boolean fullPending;
    private volatile ScanStatus current = new ScanStatus("idle", null, null, null, 0, 0, 0, null);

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

    synchronized ScanStatus start() {
        if (current.state().equals("running") || current.state().equals("unconfigured")) {
            return current;
        }
        return queue(List.of());
    }

    private ScanStatus queue(List<Path> changes) {
        ScanStatus started = new ScanStatus("running", UUID.randomUUID().toString(),
                Instant.now(), null, 0, 0, 0, null);
        current = started;
        worker.execute(() -> scan(started, changes));
        return started;
    }

    ScanStatus current() {
        return current;
    }

    @PreDestroy
    void stop() {
        observer.shutdownNow();
        if (watcher != null) {
            try { watcher.close(); } catch (IOException exception) { LOG.debug("关闭目录监听失败。", exception); }
        }
        worker.shutdownNow();
    }

    private void observe() {
        long lastEvent = 0;
        long fullAt = System.nanoTime() + TimeUnit.DAYS.toNanos(1);
        long retryAt = 0;
        boolean online = Files.isDirectory(properties.mediaRoot());
        try {
            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key = watcher.poll(1, TimeUnit.SECONDS);
                if (key != null) {
                    lastEvent = System.nanoTime();
                    Path directory = (Path) key.watchable();
                    for (var event : key.pollEvents()) {
                        if (event.kind() == StandardWatchEventKinds.OVERFLOW) fullPending = true;
                        else if (event.context() instanceof Path name && watchablePath(name)) {
                            Path changed = directory.resolve(name);
                            if (event.kind() != StandardWatchEventKinds.ENTRY_MODIFY || LibraryFiles.mimeType(changed) != null) {
                                pending.add(changed);
                            }
                        }
                    }
                    if (!key.reset()) pending.add(directory);
                }
                long now = System.nanoTime();
                boolean present = Files.isDirectory(properties.mediaRoot());
                if (present != online) {
                    online = present;
                    fullPending = true;
                    if (!online && rootWatch != null) rootWatch.cancel();
                }
                if (now >= fullAt || ("failed".equals(current.state()) && now >= retryAt)) {
                    fullPending = true;
                    fullAt = now + TimeUnit.DAYS.toNanos(1);
                    retryAt = now + TimeUnit.SECONDS.toNanos(15);
                }
                if (fullPending || (!pending.isEmpty() && now - lastEvent >= TimeUnit.SECONDS.toNanos(2))) {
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
        } catch (java.nio.file.ClosedWatchServiceException exception) {
            // 服务正在退出。
        }
    }

    private static boolean watchablePath(Path path) {
        for (Path part : path) if (part.toString().equalsIgnoreCase(StorageService.WORK_DIR)) return false;
        return true;
    }

    private void watchDirectory(Path root, Path directory) throws IOException {
        if (watcher == null) return;
        WatchEvent.Kind<?>[] events = { StandardWatchEventKinds.ENTRY_CREATE, StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY };
        if (Platform.isWindows()) {
            // 仅打开根目录的监听句柄，允许用户在 Windows 中改名或移动子目录。
            if (directory.equals(root) && (rootWatch == null || !rootWatch.isValid() || !root.equals(rootWatch.watchable()))) {
                if (rootWatch != null) rootWatch.cancel();
                rootWatch = root.register(watcher, events, ExtendedWatchEventModifier.FILE_TREE);
            }
        } else directory.register(watcher, events);
    }

    private void periodic() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                TimeUnit.DAYS.sleep(1);
                start();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private void scan(ScanStatus started, List<Path> changes) {
        ScanCounts counts = new ScanCounts();
        try {
            Path root = files.root();
            var visitor = new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attrs) throws IOException {
                    if ((!directory.equals(root) && directory.getFileName().toString().equalsIgnoreCase(StorageService.WORK_DIR))
                            || !directory.equals(directory.toRealPath())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    folders.remember(root.relativize(directory).toString(), attrs.lastModifiedTime().toMillis(), started.id());
                    watchDirectory(root, directory);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("扫描已停止。");
                    }
                    if (attrs.isRegularFile() && LibraryFiles.mimeType(file) != null) {
                        try {
                            if (file.equals(file.toRealPath()) && Files.isReadable(file)) {
                                inspect(root, file, root.relativize(file).toString(), attrs, started.id(), counts);
                            }
                        } catch (NoSuchFileException exception) {
                            // 文件被移走时，扫描继续并在本轮结束后更新索引。
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            };
            if (changes.isEmpty()) Files.walkFileTree(root, visitor);
            else for (Path changed : changes) {
                if (!changed.startsWith(root)) continue;
                try {
                    Files.walkFileTree(changed, visitor);
                } catch (NoSuchFileException exception) {
                    // 删除后的路径在本轮结束时标记。
                }
            }
            files.root();
            int missing = 0;
            synchronized (this) {
                if (changes.isEmpty() || changes.contains(root)) {
                    missing = index.markMissing(started.id());
                    folders.markMissing(started.id());
                } else for (Path changed : changes) {
                    if (!changed.startsWith(root)) continue;
                    String relative = root.relativize(changed).toString();
                    index.markMissingUnder(relative, started.id());
                    folders.markMissingUnder(relative, started.id());
                }
                current = started.finish("complete", counts, missing, null);
            }
            LOG.info("扫描完成。已检查 {} 个文件，{} 个读取参数失败，{} 个文件已移出媒体库。",
                    counts.files, counts.failures, missing);
        } catch (IOException | RuntimeException exception) {
            current = started.finish("failed", counts, 0, "扫描未完成。请检查视频目录是否可读后重试。");
            LOG.warn("扫描未完成。", exception);
        }
    }

    synchronized void registerFolder(String relative, long modifiedAt) {
        folders.remember(relative, modifiedAt, current.state().equals("running") ? current.id() : "created");
    }

    synchronized void registerPublished(Path file, String relative, MediaMetadata metadata) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
        index.save(relative, attrs.size(), attrs.lastModifiedTime().toMillis(), metadata,
                current.state().equals("running") ? current.id() : "uploaded", FileIdentity.read(file, attrs));
    }

    private void inspect(Path root, Path file, String relative, BasicFileAttributes attrs, String scanId, ScanCounts counts)
            throws IOException {
        counts.files++;
        long modifiedAt = attrs.lastModifiedTime().toMillis();
        String identity = FileIdentity.read(file, attrs);
        index.identify(root, relative, identity);
        if (index.hasCurrentMetadata(relative, attrs.size(), modifiedAt)) {
            index.markSeen(relative, scanId);
            return;
        }
        boolean readable = LibraryFiles.readable(LibraryFiles.extension(file));
        MediaMetadata metadata = null;
        try {
            if (!readable) metadata = probe.read(file);
        } catch (IOException | JacksonException exception) {
            LOG.warn("无法读取视频参数。文件为 {}，原因是 {}", relative, exception.getMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("扫描已停止。", exception);
        }
        BasicFileAttributes latest = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.size() != latest.size() || !attrs.lastModifiedTime().equals(latest.lastModifiedTime())) {
            index.markSeen(relative, scanId);
            return;
        }
        if (metadata == null && !readable) {
            counts.failures++;
        }
        index.save(relative, attrs.size(), modifiedAt, metadata, scanId, identity);
    }

    record ScanStatus(String state, String id, Instant startedAt, Instant finishedAt,
                      int files, int failures, int missing, String message) {

        private ScanStatus finish(String state, ScanCounts counts, int missing, String message) {
            return new ScanStatus(state, id, startedAt, Instant.now(), counts.files, counts.failures, missing, message);
        }
    }

    private static class ScanCounts {
        private int files;
        private int failures;
    }
}
