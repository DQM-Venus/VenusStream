package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.channels.FileChannel;
import java.sql.SQLException;
import java.util.Set;
import java.util.TreeSet;

import com.venus.stream.VenusProperties;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration
class MediaDatabase {

    @Bean
    FileChannel databaseLock(VenusProperties properties) throws IOException {
        var channel = DatabaseBackups.lockChannel(properties.dataDir().toAbsolutePath().normalize());
        if (channel.tryLock() != null) return channel;
        channel.close();
        throw new IOException("数据库已被另一个 VenusStream 进程打开。");
    }

    @Bean
    SQLiteDataSource mediaDataSource(VenusProperties properties, FileChannel databaseLock) throws IOException, SQLException {
        Path directory = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize());
        boolean existing = Files.isRegularFile(directory.resolve(DatabaseBackups.DATABASE));
        SQLiteConfig config = new SQLiteConfig();
        config.setBusyTimeout(5000);
        config.enforceForeignKeys(true);
        SQLiteDataSource source = new SQLiteDataSource(config);
        source.setUrl("jdbc:sqlite:" + directory.resolve("venusstream.sqlite"));
        JdbcTemplate jdbc = new JdbcTemplate(source);
        int prior = jdbc.queryForObject("PRAGMA user_version", Integer.class);
        if (prior > DatabaseBackups.SCHEMA) throw new IllegalStateException("当前数据库来自较新的 VenusStream 版本。");
        if (existing && prior < DatabaseBackups.SCHEMA) DatabaseBackups.snapshot(directory, "upgrade");
        jdbc.queryForObject("PRAGMA journal_mode=WAL", String.class);
        new ResourceDatabasePopulator(new ClassPathResource("db/media.sql")).execute(source);
        TransactionTemplate tx = new TransactionTemplate(new JdbcTransactionManager(source));
        tx.executeWithoutResult(status -> {
            int version = jdbc.queryForObject("PRAGMA user_version", Integer.class);
            if (version < 2) {
                new ResourceDatabasePopulator(new ClassPathResource("db/upgrade.sql")).execute(source);
                jdbc.execute("ALTER TABLE media ADD COLUMN parent_path TEXT NOT NULL DEFAULT ''");
                jdbc.execute("CREATE INDEX idx_media_parent ON media (available, parent_path)");
                restoreFolders(jdbc);
                jdbc.execute("PRAGMA user_version=2");
            }
            if (version < 3) {
                jdbc.execute("ALTER TABLE media ADD COLUMN file_identity TEXT");
                jdbc.execute("CREATE INDEX idx_media_file_identity ON media(file_identity)");
                jdbc.execute("PRAGMA user_version=3");
            }
            if (version < 4) {
                jdbc.execute("ALTER TABLE playback_history ADD COLUMN device_id TEXT");
                jdbc.execute("""
                        CREATE TABLE app_device (
                            id TEXT PRIMARY KEY,
                            name TEXT NOT NULL,
                            token_hash TEXT NOT NULL UNIQUE,
                            created_at INTEGER NOT NULL
                        )
                        """);
                jdbc.execute("PRAGMA user_version=4");
            }
            if (version < 5) {
                jdbc.execute("""
                        CREATE TABLE reader_progress (
                            media_id TEXT PRIMARY KEY REFERENCES media(id),
                            revision TEXT NOT NULL,
                            page_id TEXT,
                            text_offset INTEGER,
                            encoding TEXT,
                            updated_at INTEGER NOT NULL
                        )
                        """);
                jdbc.execute("CREATE INDEX idx_reader_updated_at ON reader_progress(updated_at DESC)");
                jdbc.execute("PRAGMA user_version=5");
            }
        });
        return source;
    }

    @Bean
    JdbcTemplate mediaJdbc(SQLiteDataSource source) {
        return new JdbcTemplate(source);
    }

    @Bean
    TransactionTemplate mediaTransactions(SQLiteDataSource source) {
        return new TransactionTemplate(new JdbcTransactionManager(source));
    }

    private static void restoreFolders(JdbcTemplate jdbc) {
        Set<String> folders = new TreeSet<>();
        folders.add("");
        jdbc.query("SELECT relative_path,available FROM media", (row, index) ->
                new LegacyEntry(row.getString(1), row.getBoolean(2))).forEach(entry -> {
                    String parent = FolderIndex.parentOf(entry.path());
                    jdbc.update("UPDATE media SET parent_path=? WHERE relative_path=?", parent, entry.path());
                    if (entry.available()) {
                        while (folders.add(parent) && !parent.isEmpty()) {
                            parent = FolderIndex.parentOf(parent);
                        }
                    }
                });
        folders.forEach(folder -> FolderIndex.remember(jdbc, folder, 0, "migration"));
    }

    private record LegacyEntry(String path, boolean available) {
    }
}
