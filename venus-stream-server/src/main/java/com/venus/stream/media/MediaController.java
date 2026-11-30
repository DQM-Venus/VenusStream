package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Optional;

import com.venus.stream.VenusProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api")
class MediaController {

    private final VenusProperties properties;
    private final MediaIndex index;
    private final LibraryFiles files;
    private final LibraryScan scan;
    private final PlaybackTickets tickets;
    private final VideoSubtitles videoSubtitles;
    private final FolderIndex folders;

    MediaController(VenusProperties properties, MediaIndex index, LibraryFiles files, LibraryScan scan,
                    PlaybackTickets tickets, VideoSubtitles videoSubtitles, FolderIndex folders) {
        this.properties = properties;
        this.index = index;
        this.files = files;
        this.scan = scan;
        this.tickets = tickets;
        this.videoSubtitles = videoSubtitles;
        this.folders = folders;
    }

    @GetMapping("/media")
    MediaIndex.MediaPage list(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "24") int size) {
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数超出允许范围。");
        }
        return index.search(q.strip(), page, size);
    }

    @GetMapping("/media/{id}")
    MediaItem detail(@PathVariable String id) {
        return index.find(id).orElseThrow(MediaController::notFound);
    }

    @GetMapping("/media/{id}/neighbors")
    ResponseEntity<Neighbors> neighbors(@PathVariable String id) {
        var item = index.find(id).filter(media -> "video".equals(media.kind())).orElseThrow(MediaController::notFound);
        String parent = FolderIndex.parentOf(index.findPath(item.id()).orElseThrow(MediaController::notFound));
        var siblings = index.inFolder(parent, false);
        int position = 0;
        while (position < siblings.size() && !siblings.get(position).id().equals(id)) position++;
        if (position == siblings.size()) throw notFound();
        var folder = folders.findPath(parent).map(row -> new FolderIndex.Crumb(row.id(), row.name())).orElse(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Neighbors(folder,
                position > 0 ? siblings.get(position - 1) : null,
                position + 1 < siblings.size() ? siblings.get(position + 1) : null));
    }

    record Neighbors(FolderIndex.Crumb folder, MediaIndex.AudioReference previous, MediaIndex.AudioReference next) {
    }

    @GetMapping("/media/{id}/video-subtitles/{stream}")
    ResponseEntity<List<CaptionParser.Cue>> videoSubtitle(@PathVariable String id, @PathVariable int stream,
                                                         @RequestParam(defaultValue = "0") int window) {
        var item = index.find(id).filter(media -> "video".equals(media.kind())).orElseThrow(MediaController::notFound);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(videoSubtitles.cues(item, resolve(id), stream, window));
    }

    @RequestMapping(path = "/media/{id}/stream", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> stream(@PathVariable String id,
                             @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                             @RequestParam(required = false) String ticket, Principal principal,
                             HttpServletRequest request) {
        if (principal == null && !tickets.allows(id, ticket)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录或重新获取播放地址。");
        }
        return transfer(id, range, request, false);
    }

    @PostMapping("/media/{id}/ticket")
    ResponseEntity<PlaybackTickets.Ticket> ticket(@PathVariable String id) {
        index.find(id).filter(item -> !LibraryFiles.readable(item.format())).orElseThrow(MediaController::notFound);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tickets.issue(id));
    }

    @RequestMapping(path = "/media/{id}/download", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> download(@PathVariable String id,
                               @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                               HttpServletRequest request) {
        return transfer(id, range, request, true);
    }

    @RequestMapping(path = "/reader/{id}/download", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> readerDownload(@PathVariable String id,
                                      @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                                      HttpServletRequest request) {
        index.find(id).filter(item -> LibraryFiles.readable(item.format())).orElseThrow(MediaController::notFound);
        return transfer(id, range, request, true);
    }

    private ResponseEntity<?> transfer(String id, String range, HttpServletRequest request, boolean download) {
        LibraryFiles.MediaFile file = resolve(id);
        if (!download && !file.mimeType().startsWith("video/") && !file.mimeType().startsWith("audio/")) throw notFound();
        MediaType type = MediaType.parseMediaType(file.mimeType());
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.noStore());
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.setContentType(download ? MediaType.APPLICATION_OCTET_STREAM : type);
        if (download) {
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(file.path().getFileName().toString(), StandardCharsets.UTF_8).build());
        }
        if (request.getMethod().equals("HEAD")) {
            return ResponseEntity.ok().headers(headers).contentLength(file.size()).build();
        }

        FileSystemResource resource = new FileSystemResource(file.path());
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.isEmpty()) {
                    throw new IllegalArgumentException("字节范围为空。");
                }
                HttpRange.toResourceRegions(ranges, resource);
            } catch (IllegalArgumentException exception) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + file.size())
                        .contentLength(0).build();
            }
        }
        return ResponseEntity.ok().headers(headers).body(resource);
    }

    @GetMapping("/library/scan")
    LibraryScan.ScanStatus scanStatus() {
        return scan.current();
    }

    @GetMapping("/library/formats")
    java.util.List<String> formats() {
        return LibraryFiles.extensions();
    }

    @PostMapping(path = "/library/scan", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LibraryScan.ScanStatus> startScan() {
        LibraryScan.ScanStatus status = scan.start();
        if (status.state().equals("unconfigured")) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(status);
        }
        return ResponseEntity.accepted().body(status);
    }

    private LibraryFiles.MediaFile resolve(String id) {
        Optional<String> relative = properties.sampleMode() && id.equals("sample")
                ? Optional.of(properties.samplePath())
                : index.findPath(id);
        if (relative.isEmpty()) {
            throw notFound();
        }
        try {
            return files.find(relative.get()).orElseThrow(MediaController::notFound);
        } catch (IOException | InvalidPathException exception) {
            throw notFound();
        }
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到媒体或文件不可读。");
    }
}
