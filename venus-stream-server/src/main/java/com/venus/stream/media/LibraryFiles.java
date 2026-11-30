package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.venus.stream.VenusProperties;
import org.springframework.stereotype.Component;

@Component
public class LibraryFiles {

    private static final Map<String, String> AUDIO_TYPES = Map.of(
            "wav", "audio/wav",
            "mp3", "audio/mpeg",
            "flac", "audio/flac",
            "m4a", "audio/mp4",
            "aac", "audio/aac",
            "ogg", "audio/ogg",
            "oga", "audio/ogg",
            "opus", "audio/ogg");
    private static final Map<String, String> VIDEO_TYPES = Map.ofEntries(
            Map.entry("mp4", "video/mp4"), Map.entry("mkv", "video/x-matroska"),
            Map.entry("mov", "video/quicktime"), Map.entry("m4v", "video/mp4"), Map.entry("webm", "video/webm"),
            Map.entry("ts", "video/mp2t"), Map.entry("mts", "video/mp2t"), Map.entry("m2ts", "video/mp2t"),
            Map.entry("avi", "video/x-msvideo"), Map.entry("mpg", "video/mpeg"), Map.entry("mpeg", "video/mpeg"));
    private static final Map<String, String> IMAGE_TYPES = Map.of("jpg", "image/jpeg", "jpeg", "image/jpeg",
            "png", "image/png", "webp", "image/webp", "gif", "image/gif");
    private static final Set<String> ARCHIVE_TYPES = Set.of("zip", "cbz");
    private static final Set<String> TEXT_TYPES = Set.of("txt", "md", "log");

    private final VenusProperties properties;

    public LibraryFiles(VenusProperties properties) {
        this.properties = properties;
    }

    Path root() throws IOException {
        if (properties.mediaRoot() == null) {
            throw new IOException("请配置视频目录。");
        }
        Path root = properties.mediaRoot().toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("视频目录不可读。");
        }
        return root;
    }

    Optional<MediaFile> find(String relativePath) throws IOException {
        Path root = root();
        Path relative = Path.of(relativePath);
        String type = mimeType(relative);
        if (relative.getRoot() != null || type == null) {
            return Optional.empty();
        }
        Path candidate = root.resolve(relative).normalize();
        if (!candidate.startsWith(root)) {
            return Optional.empty();
        }
        Path actual = candidate.toRealPath();
        if (!actual.startsWith(root)) {
            return Optional.empty();
        }
        BasicFileAttributes attributes = Files.readAttributes(actual, BasicFileAttributes.class);
        if (!attributes.isRegularFile() || !Files.isReadable(actual)) {
            return Optional.empty();
        }
        return Optional.of(new MediaFile(actual, attributes.size(), type));
    }

    static String mimeType(Path path) {
        String extension = extension(path);
        String av = AUDIO_TYPES.getOrDefault(extension, VIDEO_TYPES.get(extension));
        if (av != null) return av;
        if (ARCHIVE_TYPES.contains(extension)) return "application/zip";
        if (TEXT_TYPES.contains(extension)) return "text/plain";
        return IMAGE_TYPES.get(extension);
    }

    static String extension(Path path) {
        Path file = path.getFileName();
        return file == null ? "" : extension(file.toString());
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String kind(String format) {
        if (format != null) {
            if (AUDIO_TYPES.containsKey(format)) return "audio";
            if (IMAGE_TYPES.containsKey(format)) return "image";
            if (ARCHIVE_TYPES.contains(format)) return "archive";
            if (TEXT_TYPES.contains(format)) return "text";
        }
        return "video";
    }

    static boolean readable(String format) {
        return format != null && (IMAGE_TYPES.containsKey(format) || ARCHIVE_TYPES.contains(format) || TEXT_TYPES.contains(format));
    }

    static String audiovisualSql(String column) {
        return column + " IN ('" + String.join("','", extensions()) + "')";
    }

    static String videoSql(String column) {
        return column + " IN ('" + String.join("','", VIDEO_TYPES.keySet()) + "')";
    }

    static Set<String> audioExtensions() {
        return AUDIO_TYPES.keySet();
    }

    static java.util.List<String> extensions() {
        return java.util.stream.Stream.concat(VIDEO_TYPES.keySet().stream(), AUDIO_TYPES.keySet().stream()).sorted().toList();
    }

    record MediaFile(Path path, long size, String mimeType) {
    }
}
