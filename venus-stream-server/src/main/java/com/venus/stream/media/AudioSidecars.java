package com.venus.stream.media;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

final class AudioSidecars {

    private static final List<String> FORMATS = List.of("vtt", "srt", "ass", "lrc");
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2,3}(?:[-_][a-z0-9]{2,8})*");
    static final String ILLUSTRATIONS = "封面插画";
    private static final String SCRIPT = "script";

    private AudioSidecars() {
    }

    static Optional<Path> album(Path directory, Path root) {
        for (Path current = directory; current != null && current.startsWith(root); current = current.getParent()) {
            if (safeDirectory(current.resolve(ILLUSTRATIONS)) || safeDirectory(current.resolve(SCRIPT))) {
                return Optional.of(current);
            }
        }
        return Optional.empty();
    }

    static List<CaptionFile> captions(Path media, Path root) {
        String filename = media.getFileName().toString();
        String full = filename.toLowerCase(Locale.ROOT);
        String base = full.substring(0, full.lastIndexOf('.'));
        List<CaptionFile> nearby = in(media.getParent(), full, base, false);
        if (!nearby.isEmpty()) return nearby;
        return album(media.getParent(), root)
                .map(folder -> in(folder.resolve(SCRIPT), full, base, true)).orElse(List.of());
    }

    private static List<CaptionFile> in(Path directory, String full, String base, boolean script) {
        if (!safeDirectory(directory)) return List.of();
        try (var entries = Files.list(directory)) {
            var options = entries.map(path -> candidate(path, full, base, script)).flatMap(Optional::stream)
                    .sorted(Comparator.comparingInt(CaptionFile::rank)
                            .thenComparingInt(file -> FORMATS.indexOf(file.track().format()))
                            .thenComparing(file -> file.track().name()))
                    .toList();
            var selected = new LinkedHashMap<String, CaptionFile>();
            for (CaptionFile file : options) {
                String key = file.track().format() + ":" + file.track().language();
                selected.putIfAbsent(key, file);
            }
            return List.copyOf(selected.values());
        } catch (IOException | java.io.UncheckedIOException exception) {
            return List.of();
        }
    }

    private static Optional<CaptionFile> candidate(Path path, String full, String base, boolean script) {
        String actualName = path.getFileName().toString();
        String lower = actualName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 1) return Optional.empty();
        String ext = lower.substring(dot + 1);
        if (script ? !ext.equals("txt") : !FORMATS.contains(ext)) return Optional.empty();
        String stem = lower.substring(0, dot);
        boolean exact = stem.equals(full) || stem.startsWith(full + ".");
        String prefix = exact ? full : base;
        if (!stem.equals(prefix) && !stem.startsWith(prefix + ".")) return Optional.empty();
        String language = stem.equals(prefix) ? "" : stem.substring(prefix.length() + 1);
        if (!language.isEmpty() && !LANGUAGE.matcher(language).matches()) return Optional.empty();
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())
                    || Files.size(path) == 0 || Files.size(path) > CaptionParser.MAX_BYTES) return Optional.empty();
            if (script && !CaptionParser.isVtt(CaptionParser.readText(path))) return Optional.empty();
        } catch (IOException exception) {
            return Optional.empty();
        }
        String id = UUID.nameUUIDFromBytes(path.toString().getBytes(StandardCharsets.UTF_8)).toString();
        var track = new CaptionTrack(id, actualName, script ? "vtt" : ext, language.replace('_', '-'));
        return Optional.of(new CaptionFile(track, path, exact ? 0 : 1));
    }

    static boolean safeDirectory(Path directory) {
        try {
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && directory.equals(directory.toRealPath());
        } catch (IOException exception) {
            return false;
        }
    }

    record CaptionTrack(String id, String name, String format, String language) {
    }

    record CaptionFile(CaptionTrack track, Path path, int rank) {
    }
}
