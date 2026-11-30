package com.venus.stream.media;

import java.security.Principal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/me")
class PersonalController {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final MediaIndex media;

    PersonalController(JdbcTemplate jdbc, TransactionTemplate transactions, MediaIndex media) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.media = media;
    }

    @GetMapping("/media/{id}")
    MediaState state(@PathVariable String id) {
        requireMedia(id);
        boolean favorite = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM media_favorite WHERE media_id=?)", Boolean.class, id));
        return jdbc.query("SELECT position_ms,duration_ms,watched,source FROM media_progress WHERE media_id=?",
                        (row, n) -> new MediaState(favorite, row.getLong(1), number(row, "duration_ms"),
                                row.getBoolean(3), row.getString(4)), id)
                .stream().findFirst().orElse(new MediaState(favorite, 0, null, false, null));
    }

    @PutMapping("/favorites/{id}")
    ResponseEntity<Void> favorite(@PathVariable String id) {
        requireMedia(id);
        jdbc.update("INSERT OR IGNORE INTO media_favorite (media_id,created_at) VALUES (?,?)", id, now());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/favorites/{id}")
    ResponseEntity<Void> unfavorite(@PathVariable String id) {
        jdbc.update("DELETE FROM media_favorite WHERE media_id=?", id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/media/{id}/playback")
    Playback begin(@PathVariable String id, Principal principal) {
        requireMedia(id);
        var device = AppSecurity.device(principal);
        String source = device == null ? "web" : "android";
        String sessionId = UUID.randomUUID().toString();
        long time = now();
        transactions.executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO playback_history (id,media_id,started_at,updated_at,source,device_id)
                    VALUES (?,?,?,?,?,?)
                    """, sessionId, id, time, time, source, device == null ? null : device.id());
            jdbc.update("""
                    INSERT INTO media_progress (media_id,position_ms,watched,updated_at,source,session_id)
                    VALUES (?,0,0,?,?,?)
                    ON CONFLICT(media_id) DO UPDATE SET session_id=excluded.session_id
                    """, id, time, source, sessionId);
        });
        return new Playback(sessionId);
    }

    @PutMapping("/playback/{sessionId}")
    ResponseEntity<Void> tick(@PathVariable String sessionId, @RequestBody Tick event, Principal principal) {
        var device = AppSecurity.device(principal);
        String source = device == null ? "web" : "android";
        long position = checkedPosition(event.positionMs(), event.durationMs());
        if (event.seq() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "观看进度序号无效。");
        }
        long time = now();
        transactions.executeWithoutResult(tx -> {
            int applied = jdbc.update("""
                    UPDATE playback_history SET position_ms=?,duration_ms=?,watched=?,updated_at=?,event_seq=?
                    WHERE id=? AND source=? AND device_id IS ? AND event_seq<?
                    """, position, event.durationMs(), event.ended(), time, event.seq(), sessionId,
                    source, device == null ? null : device.id(), event.seq());
            if (applied == 1) {
                jdbc.update("""
                        UPDATE media_progress SET position_ms=?,duration_ms=?,watched=?,updated_at=?,source=?
                        WHERE session_id=?
                        """, position, event.durationMs(), event.ended(), time, source, sessionId);
            }
        });
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/media/{id}/progress")
    ResponseEntity<Void> manual(@PathVariable String id, @RequestBody Manual entry) {
        MediaItem item = requireMedia(id);
        Double duration = item.metadata() == null ? null : item.metadata().durationSeconds();
        Long durationMs = duration == null ? null : Math.round(duration * 1000);
        long position = checkedPosition(entry.positionMs(), durationMs);
        long time = now();
        transactions.executeWithoutResult(tx -> {
            jdbc.update("""
                    INSERT INTO media_progress (media_id,position_ms,duration_ms,watched,updated_at,source,session_id)
                    VALUES (?,?,?,?,?,'manual',NULL)
                    ON CONFLICT(media_id) DO UPDATE SET position_ms=excluded.position_ms,
                        duration_ms=excluded.duration_ms,watched=excluded.watched,updated_at=excluded.updated_at,
                        source='manual',session_id=NULL
                    """, id, position, durationMs, entry.watched(), time);
            if (position > 0 || entry.watched()) {
                jdbc.update("""
                        INSERT INTO playback_history (id,media_id,position_ms,duration_ms,watched,
                            started_at,updated_at,source,event_seq)
                        VALUES (?,?,?,?,?,?,?,'manual',0)
                        """, UUID.randomUUID().toString(), id, position, durationMs, entry.watched(), time, time);
            }
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{view:favorites|continue|history}")
    Shelf shelf(@PathVariable String view, @RequestParam(defaultValue = "0") int page,
                @RequestParam(defaultValue = "24") int size,
                @RequestParam(defaultValue = "false") boolean includeReadable) {
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数无效。");
        }
        String selected = switch (view) {
            case "favorites" -> """
                    SELECT m.id,m.id AS media_id,m.title,m.format,m.available,
                        COALESCE(p.position_ms,0) AS position_ms,p.duration_ms,COALESCE(p.watched,0) AS watched,
                        f.created_at AS activity_at,p.source
                    FROM media_favorite f JOIN media m ON m.id=f.media_id
                         LEFT JOIN media_progress p ON p.media_id=m.id
                    """;
            case "continue" -> """
                    SELECT m.id,m.id AS media_id,m.title,m.format,m.available,
                        p.position_ms,p.duration_ms,p.watched,p.updated_at AS activity_at,p.source
                    FROM media_progress p JOIN media m ON m.id=p.media_id
                    WHERE p.watched=0 AND p.position_ms>0 AND m.available=1
                    """;
            case "history" -> """
                    SELECT h.id,m.id AS media_id,m.title,m.format,m.available,
                        h.position_ms,h.duration_ms,h.watched,h.updated_at AS activity_at,h.source
                    FROM playback_history h JOIN media m ON m.id=h.media_id WHERE h.event_seq>=0
                    """;
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该观看列表。");
        };
        String rows = includeReadable && view.equals("favorites") ? selected
                : "SELECT * FROM (" + selected + ") WHERE " + LibraryFiles.audiovisualSql("format");
        return transactions.execute(tx -> {
            long total = jdbc.queryForObject("SELECT COUNT(*) FROM (" + rows + ")", Long.class);
            List<HistoryItem> items = jdbc.query("SELECT * FROM (" + rows + ") ORDER BY activity_at DESC, id LIMIT ? OFFSET ?",
                    (row, n) -> new HistoryItem(row.getString("id"), row.getString("media_id"), row.getString("title"),
                            row.getString("format"), row.getBoolean("available"), row.getLong("position_ms"),
                            number(row, "duration_ms"), row.getBoolean("watched"), row.getLong("activity_at"),
                            row.getString("source"), LibraryFiles.kind(row.getString("format"))),
                    size, (long) page * size);
            return new Shelf(items, total, page, size);
        });
    }

    private MediaItem requireMedia(String id) {
        return media.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到影片。"));
    }

    private static long checkedPosition(long position, Long duration) {
        if (position < 0 || (duration != null && (duration <= 0 || position > duration + 1000))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "观看位置超出影片时长。");
        }
        return duration == null ? position : Math.min(position, duration);
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private static Long number(ResultSet row, String key) throws SQLException {
        Number value = (Number) row.getObject(key);
        return value == null ? null : value.longValue();
    }

    record MediaState(boolean favorite, long positionMs, Long durationMs, boolean watched, String source) {
    }

    record Playback(String id) {
    }

    record Tick(long seq, long positionMs, Long durationMs, boolean ended) {
    }

    record Manual(long positionMs, boolean watched) {
    }

    record Shelf(List<HistoryItem> items, long total, int page, int size) {
    }

    record HistoryItem(String id, String mediaId, String title, String format, boolean available, long positionMs,
                       Long durationMs, boolean watched, long activityAt, String source, String kind) {
    }
}
