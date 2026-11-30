package com.venus.stream.media;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/maintenance")
class LibraryMaintenanceController {
    private final DatabaseBackups backups;
    private final MediaIndex media;
    private final LibraryFiles files;

    LibraryMaintenanceController(DatabaseBackups backups, MediaIndex media, LibraryFiles files) {
        this.backups = backups;
        this.media = media;
        this.files = files;
    }

    @GetMapping("/backups")
    ResponseEntity<List<DatabaseBackups.Snapshot>> backups(HttpServletRequest request) throws IOException {
        local(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(backups.list());
    }

    @PostMapping("/backups")
    ResponseEntity<DatabaseBackups.Snapshot> backup(HttpServletRequest request) {
        local(request);
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(backups.create());
        } catch (IOException | SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法创建数据库备份。", exception);
        }
    }

    @GetMapping("/missing")
    List<MediaIndex.RelinkEntry> missing(HttpServletRequest request, @RequestParam(defaultValue = "") String query) {
        local(request);
        return media.relinkOptions(false, query.strip());
    }

    @GetMapping("/targets")
    List<MediaIndex.RelinkEntry> targets(HttpServletRequest request, @RequestParam(defaultValue = "") String query) {
        local(request);
        return media.relinkOptions(true, query.strip());
    }

    @PostMapping("/relink")
    ResponseEntity<Void> relink(HttpServletRequest request, @RequestBody Relink input) throws IOException {
        local(request);
        media.relink(files, input.missingId(), input.targetId());
        return ResponseEntity.noContent().build();
    }

    private static void local(HttpServletRequest request) {
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上管理媒体库。");
        }
    }

    record Relink(String missingId, String targetId) {
    }
}
