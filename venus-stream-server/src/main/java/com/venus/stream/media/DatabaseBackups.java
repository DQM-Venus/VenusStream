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

@Service
public class DatabaseBackups {
    static final String DATABASE = "venusstream.sqlite";
    static final int SCHEMA = 5;
    private final Path directory;
    private final java.util.concurrent.ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    DatabaseBackups(VenusProperties properties) {
        directory = properties.dataDir().toAbsolutePath().normalize();
    }

    @EventListener(ApplicationReadyEvent.class)
    void schedule() {
        scheduler.scheduleWithFixedDelay(this::automatic, 2, 3600, TimeUnit.SECONDS);
    }

    @PreDestroy
    void close() {
        scheduler.shutdownNow();
    }

    List<Snapshot> list() throws IOException {
        Path folder = directory.resolve("backups");
        if (!Files.isDirectory(folder)) return List.of();
        try (var paths = Files.list(folder)) {
            return paths.filter(Files::isRegularFile).map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("(auto|manual|upgrade|before-restore)-[0-9]{13}-[a-f0-9]{8}\\.sqlite"))
                    .map(name -> new Snapshot(name, Instant.ofEpochMilli(Long.parseLong(name.split("-")[name.startsWith("before-restore") ? 2 : 1]))))
                    .sorted(Comparator.comparing(Snapshot::createdAt).reversed()).toList();
        }
    }

    synchronized Snapshot create() throws IOException, SQLException {
        return snapshot(directory, "manual");
    }

    private synchronized void automatic() {
        try {
            var copies = list().stream().filter(copy -> copy.name().startsWith("auto-")).toList();
            if (copies.isEmpty() || copies.getFirst().createdAt().isBefore(Instant.now().minus(Duration.ofDays(1)))) {
                snapshot(directory, "auto");
                copies = list().stream().filter(copy -> copy.name().startsWith("auto-")).toList();
            }
            for (var old : copies.stream().skip(7).toList()) Files.deleteIfExists(directory.resolve("backups").resolve(old.name()));
        } catch (IOException | SQLException exception) {
            LoggerFactory.getLogger(DatabaseBackups.class).warn("自动备份失败。", exception);
        }
    }

    static Snapshot snapshot(Path directory, String type) throws IOException, SQLException {
        Path backup = Files.createDirectories(directory.resolve("backups"));
        Instant timestamp = Instant.now();
        String name = type + "-" + timestamp.toEpochMilli() + "-" + UUID.randomUUID().toString().substring(0, 8) + ".sqlite";
        Path staged = Files.createTempFile(backup, "快照-", ".part");
        try {
            try (var db = connect(directory.resolve(DATABASE)); var copy = db.prepareStatement("VACUUM INTO ?")) {
                copy.setString(1, staged.toString());
                copy.execute();
            }
            validate(staged);
            Files.move(staged, backup.resolve(name), StandardCopyOption.ATOMIC_MOVE);
            return new Snapshot(name, timestamp);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    public static void restore(Path directory, Path backup) throws IOException, SQLException {
        directory = directory.toAbsolutePath().normalize();
        Path current = directory.resolve(DATABASE);
        if (!Files.isRegularFile(current)) throw new IOException("找不到现有数据库。");
        try (var channel = lockChannel(directory); var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("请先结束 VenusStream。");
            Path staged = Files.createTempFile(directory, "恢复-", ".part");
            try {
                Files.copy(backup, staged, StandardCopyOption.REPLACE_EXISTING);
                validate(staged);
                snapshot(directory, "before-restore");
                try (var db = connect(current); var statement = db.createStatement();
                     var checkpoint = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
                    if (!checkpoint.next() || checkpoint.getInt(1) != 0) throw new IOException("数据库仍在使用。");
                }
                Files.deleteIfExists(directory.resolve(DATABASE + "-wal"));
                Files.deleteIfExists(directory.resolve(DATABASE + "-shm"));
                Files.move(staged, current, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    static FileChannel lockChannel(Path directory) throws IOException {
        Files.createDirectories(directory);
        return FileChannel.open(directory.resolve("database.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    private static Connection connect(Path database) throws SQLException {
        return DriverManager.getConnection("jdbc:sqlite:" + database);
    }

    private static void validate(Path database) throws SQLException, IOException {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro&immutable=1");
             var statement = db.createStatement()) {
            try (var check = statement.executeQuery("PRAGMA quick_check")) {
                if (!check.next() || !"ok".equals(check.getString(1))) throw new IOException("备份文件损坏。");
            }
            try (var check = statement.executeQuery("PRAGMA foreign_key_check")) {
                if (check.next()) throw new IOException("备份中的媒体记录不完整。");
            }
            try (var version = statement.executeQuery("PRAGMA user_version")) {
                if (!version.next() || version.getInt(1) > SCHEMA) throw new IOException("备份版本不受支持。");
            }
            try (var tables = statement.executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='media'")) {
                if (!tables.next() || tables.getInt(1) != 1) throw new IOException("文件不是 VenusStream 数据库。");
            }
        }
    }

    record Snapshot(String name, Instant createdAt) {
    }
}
