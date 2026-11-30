package com.venus.stream.media;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import me.desair.tus.server.TusFileUploadService;
import me.desair.tus.server.exception.TusException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class UploadController {

    private static final long MAX_BYTES = 64L << 30;
    private static final String ENDPOINT = "/api/uploads";

    private final JdbcTemplate jdbc;
    private final StorageService storage;
    private final LibraryScan scan;
    private final MediaProbe probe;
    private TusFileUploadService service;
    private Path stagePath;

    UploadController(JdbcTemplate jdbc, StorageService storage, LibraryScan scan, MediaProbe probe) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.scan = scan;
        this.probe = probe;
    }

    @RequestMapping(path = {ENDPOINT, ENDPOINT + "/{id}"}, method = {
            RequestMethod.POST, RequestMethod.PATCH, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.DELETE
    })
    void transfer(HttpServletRequest request, HttpServletResponse response, Principal principal) throws IOException {
        Path stage = storage.uploadStorage();
        if (request.getRequestURI().equals(ENDPOINT) && request.getMethod().equals("POST")) {
            Map<String, String> metadata = metadata(request.getHeader("Upload-Metadata"));
            Path target = target(metadata);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw conflict();
            }
            long length = length(request.getHeader("Upload-Length"));
            if (Files.getFileStore(stage).getUsableSpace() / 2 < length) {
                throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "磁盘剩余空间不足。");
            }
        }
        uploadService(stage).process(request, response, principal.getName());
    }

    @PostMapping(ENDPOINT + "/{id}/complete")
    synchronized ResponseEntity<Void> complete(@PathVariable String id, Principal principal)
            throws IOException, InterruptedException, TusException {
        if (!id.matches("[0-9a-fA-F-]{36}")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到上传任务。");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM completed_upload WHERE id=?)",
                Boolean.class, id))) {
            return ResponseEntity.noContent().build();
        }
        Path stage = storage.uploadStorage();
        TusFileUploadService tus = uploadService(stage);
        String url = ENDPOINT + "/" + id;
        String owner = principal.getName();
        var info = tus.getUploadInfo(url, owner);
        if (info == null || info.isUploadInProgress() || info.getLength() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上传还未完成或已失效。");
        }
        Path target = target(info.getMetadata());
        Path part = stage.resolve("release-" + id + ".part");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !(Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(target, part))) {
            throw conflict();
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(part);
            try (var input = tus.getUploadedBytes(url, owner)) {
                Files.copy(input, part);
            }
        }
        if (Files.size(part) != info.getLength()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上传后的文件长度不匹配。");
        }
        MediaMetadata metadata;
        String mimeType = LibraryFiles.mimeType(target);
        try {
            // 临时文件以 .part 结尾，按已校验的目标名称选择探测类型。
            metadata = probe.read(part, mimeType);
        } catch (IOException exception) {
            String kind = mimeType.startsWith("audio/") ? "音频" : "视频";
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "上传的文件中没有可读取的" + kind + "流。");
        }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                // NTFS 在创建硬链接时拒绝同名目标，已上传的视频因此一次性可见。
                Files.createLink(target, part);
            } catch (FileAlreadyExistsException exception) {
                throw conflict();
            }
        }
        if (!Files.isSameFile(target, part)) {
            throw conflict();
        }
        scan.registerPublished(target, storage.relative(target), metadata);
        jdbc.update("INSERT INTO completed_upload(id) VALUES (?)", id);
        Files.deleteIfExists(part);
        tus.deleteUpload(url, owner);
        return ResponseEntity.noContent().build();
    }

    private Path target(Map<String, String> metadata) throws IOException {
        String filename = StorageService.checkedName(metadata.get("filename"));
        if (!LibraryFiles.extensions().contains(LibraryFiles.extension(Path.of(filename)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "此文件扩展名不受支持。请使用网页上传入口中列出的音频或视频格式。");
        }
        return storage.destination(metadata.getOrDefault("folderId", ""), filename);
    }

    private synchronized TusFileUploadService uploadService(Path stage) throws IOException {
        if (service == null || !stage.equals(stagePath)) {
            service = new TusFileUploadService().withStoragePath(stage.toString())
                    .withUploadUri(ENDPOINT).withMaxUploadSize(MAX_BYTES)
                    .withUploadExpirationPeriod(Duration.ofDays(2).toMillis());
            service.cleanup();
            stagePath = stage;
        }
        return service;
    }

    private static long length(String value) {
        try {
            long length = Long.parseLong(value);
            if (length <= 0 || length > MAX_BYTES) {
                throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "单文件支持 1 字节至 64 GiB。");
            }
            return length;
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "需要提供有效的文件长度。");
        }
    }

    private static Map<String, String> metadata(String value) {
        if (value == null || value.length() > 4096) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上传信息无效。");
        }
        Map<String, String> result = new HashMap<>();
        try {
            for (String field : value.split(",")) {
                String[] pair = field.strip().split(" ", 2);
                if (pair.length == 2) {
                    result.put(pair[0], new String(Base64.getDecoder().decode(pair[1]), StandardCharsets.UTF_8));
                }
            }
            return result;
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上传信息无效。");
        }
    }

    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "存在同名文件，请换一个名称再上传。");
    }
}
