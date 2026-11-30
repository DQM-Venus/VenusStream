package com.venus.stream.media;

import java.security.Principal;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/media/{mediaId}/compatible")
class CompatiblePlaybackController {
    private final CompatiblePlayback playback;

    CompatiblePlaybackController(CompatiblePlayback playback) {
        this.playback = playback;
    }

    @PostMapping
    ResponseEntity<CompatiblePlayback.State> create(@PathVariable String mediaId, Principal owner,
                                                     @RequestBody CompatiblePlayback.Start input) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(playback.create(mediaId, owner.getName(), input));
    }

    @GetMapping("/{id}")
    ResponseEntity<CompatiblePlayback.State> status(@PathVariable String mediaId, @PathVariable String id, Principal owner) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(playback.status(mediaId, owner.getName(), id));
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> cancel(@PathVariable String mediaId, @PathVariable String id, Principal owner) {
        playback.cancel(mediaId, owner.getName(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/{name}")
    ResponseEntity<FileSystemResource> asset(@PathVariable String mediaId, @PathVariable String id,
                                               @PathVariable String name, Principal owner) {
        var path = playback.asset(mediaId, owner.getName(), id, name);
        String type = name.endsWith(".ts") ? "video/mp2t"
                : name.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp4";
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType(type))
                .body(new FileSystemResource(path));
    }
}
