package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/media/{id}")
class AudioController {

    private final LibraryFiles files;
    private final MediaIndex index;
    private final FolderIndex folders;

    AudioController(LibraryFiles files, MediaIndex index, FolderIndex folders) {
        this.files = files;
        this.index = index;
        this.folders = folders;
    }

    @GetMapping("/audio")
    ResponseEntity<AudioContext> context(@PathVariable String id) {
        String relative = index.findPath(id).orElseThrow(AudioController::missingAudio);
        Path file = audioFile(relative);
        String parent = FolderIndex.parentOf(relative);
        List<MediaIndex.AudioReference> tracks = index.audioIn(parent);
        int current = 0;
        while (current < tracks.size() && !tracks.get(current).id().equals(id)) current++;
        if (current == tracks.size()) throw missingAudio();
        String folderId = folders.findPath(parent).map(FolderIndex.Folder::id).orElse(null);
        String previous = current > 0 ? tracks.get(current - 1).id() : null;
        String next = current + 1 < tracks.size() ? tracks.get(current + 1).id() : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new AudioContext(folderId, previous, next, captions(file).stream().map(AudioSidecars.CaptionFile::track).toList()));
    }

    @GetMapping("/captions/{trackId}")
    ResponseEntity<List<CaptionParser.Cue>> caption(@PathVariable String id, @PathVariable String trackId) {
        Path file = audioFile(index.findPath(id).orElseThrow(AudioController::missingAudio));
        var track = captions(file).stream().filter(option -> option.track().id().equals(trackId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到此字幕。"));
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                    CaptionParser.parse(CaptionParser.readText(track.path()), track.track().format()));
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "字幕格式不正确或文件无法读取。");
        }
    }

    private Path audioFile(String relative) {
        try {
            return files.find(relative).filter(file -> file.mimeType().startsWith("audio/"))
                    .orElseThrow(AudioController::missingAudio).path();
        } catch (IOException exception) {
            throw missingAudio();
        }
    }

    private List<AudioSidecars.CaptionFile> captions(Path file) {
        try {
            return AudioSidecars.captions(file, files.root());
        } catch (IOException exception) {
            return List.of();
        }
    }

    private static ResponseStatusException missingAudio() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该音频。");
    }

    record AudioContext(String folderId, String previousId, String nextId, List<AudioSidecars.CaptionTrack> captions) {
    }
}
