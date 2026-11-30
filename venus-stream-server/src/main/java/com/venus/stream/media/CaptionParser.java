package com.venus.stream.media;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import java.util.regex.Pattern;

final class CaptionParser {

    static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_CUES = 20_000;
    private static final Pattern TIMING = Pattern.compile("^\\s*(\\S+)\\s+-->\\s+(\\S+)(?:\\s.*)?$");
    private static final Pattern CLOCK = Pattern.compile("(?:(\\d{1,5}):)?(\\d{1,5}):([0-5]\\d)[.,](\\d{1,3})");
    private static final Pattern LRC_TIME = Pattern.compile("\\[(\\d{1,5}:[0-5]\\d(?:[.:]\\d{1,3})?)\\]");
    private static final Pattern LRC_OFFSET = Pattern.compile("^\\s*\\[offset:\\s*([+-]?\\d{1,9})\\s*\\]\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
    private static final Pattern WORD_TIME = Pattern.compile("<\\d{1,5}:[0-5]\\d(?:[.:]\\d{1,3})?>");
    private static final Pattern ASS_DRAWING = Pattern.compile("\\{[^}]*\\\\p[1-9]");

    private CaptionParser() {
    }

    static String readText(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        if (bytes.length > MAX_BYTES) throw new IOException("字幕文件超过大小限制。");
        var body = ByteBuffer.wrap(bytes);
        if (bytes.length >= 2) {
            int prefix = body.getShort(0) & 0xffff;
            if (prefix == 0xfffe) return StandardCharsets.UTF_16LE.newDecoder().decode(body.position(2)).toString();
            if (prefix == 0xfeff) return StandardCharsets.UTF_16BE.newDecoder().decode(body.position(2)).toString();
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(body).toString().replaceFirst("^\\uFEFF", "");
        } catch (CharacterCodingException exception) {
            return Charset.forName("GB18030").newDecoder().decode(body.rewind()).toString();
        }
    }

    static boolean isVtt(String text) {
        return text.matches("(?s)^WEBVTT(?:[ \\t\\r\\n].*|$)");
    }

    static List<Cue> parseVideoWindow(String text) throws IOException {
        if ("WEBVTT".equals(text.strip())) return List.of();
        return parse(text, "vtt");
    }

    static List<Cue> parse(String text, String format) throws IOException {
        String lines = text.replace("\r\n", "\n").replace('\r', '\n');
        List<Cue> cues = switch (format) {
            case "vtt" -> isVtt(lines) ? timed(lines, true) : List.of();
            case "srt" -> timed(lines, false);
            case "ass" -> ass(lines);
            case "lrc" -> lrc(lines);
            default -> List.of();
        };
        if (cues.isEmpty() || cues.size() > MAX_CUES) throw new IOException("找不到有效字幕，或字幕条数超出限制。");
        return cues.stream().sorted(Comparator.comparingLong(Cue::startMs)).toList();
    }

    private static List<Cue> timed(String text, boolean vtt) {
        var cues = new ArrayList<Cue>();
        String[] blocks = text.split("\\n[ \\t]*\\n");
        for (int i = vtt ? 1 : 0; i < blocks.length; i++) {
            String block = blocks[i];
            String[] lines = block.split("\n");
            if (lines.length < 2 || (vtt && lines[0].matches("NOTE(?:[ \\t].*)?|STYLE|REGION"))) continue;
            int index = lines[0].contains("-->") ? 0 : 1;
            if (index + 1 >= lines.length) continue;
            var timing = TIMING.matcher(lines[index]);
            if (!timing.matches()) continue;
            String body = String.join("\n", java.util.Arrays.copyOfRange(lines, index + 1, lines.length));
            add(cues, clock(timing.group(1)), clock(timing.group(2)), clean(body));
        }
        return cues;
    }

    private static List<Cue> ass(String text) {
        var cues = new ArrayList<Cue>();
        boolean events = false;
        List<String> columns = List.of("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv",
                "effect", "text");
        for (String line : text.split("\n")) {
            String lower = line.stripLeading().toLowerCase(Locale.ROOT);
            if (lower.startsWith("[")) events = lower.strip().equals("[events]");
            if (!events) continue;
            if (lower.startsWith("format:")) {
                columns = java.util.Arrays.stream(lower.substring(7).split(",")).map(String::strip).toList();
            } else if (lower.startsWith("dialogue:")) {
                int start = columns.indexOf("start");
                int end = columns.indexOf("end");
                int body = columns.indexOf("text");
                String[] values = line.stripLeading().substring(9).split(",", columns.size());
                if (values.length != columns.size() || start < 0 || end < 0 || body < 0) continue;
                String dialogue = values[body];
                if (ASS_DRAWING.matcher(dialogue).find()) continue;
                dialogue = dialogue.replaceAll("\\{[^}]*}", "").replace("\\N", "\n").replace("\\n", "\n")
                        .replace("\\h", " ");
                add(cues, clock(values[start].strip()), clock(values[end].strip()), dialogue.strip());
            }
        }
        return cues;
    }

    private static List<Cue> lrc(String text) {
        var offsetTag = LRC_OFFSET.matcher(text);
        // LRC 的正偏移使字幕提前出现。
        long offset = offsetTag.find() ? Long.parseLong(offsetTag.group(1)) : 0;
        var byTime = new TreeMap<Long, List<String>>();
        for (String line : text.split("\n")) {
            String trimmed = line.stripLeading();
            var matcher = LRC_TIME.matcher(trimmed);
            var positions = new ArrayList<Long>();
            int next = 0;
            while (matcher.find(next) && matcher.start() == next) {
                String stamp = matcher.group(1);
                int colon = stamp.lastIndexOf(':');
                if (stamp.indexOf(':') != colon) stamp = stamp.substring(0, colon) + "." + stamp.substring(colon + 1);
                long start = clock(stamp.contains(".") ? stamp : stamp + ".0");
                if (start >= 0) positions.add(Math.max(0, start - offset));
                next = matcher.end();
                while (next < trimmed.length() && Character.isWhitespace(trimmed.charAt(next))) next++;
            }
            String body = WORD_TIME.matcher(trimmed.substring(next)).replaceAll("").strip();
            for (Long position : positions) {
                byTime.computeIfAbsent(position, ignored -> new ArrayList<>()).add(body);
            }
        }
        var cues = new ArrayList<Cue>();
        Long previous = null;
        for (var entry : byTime.entrySet()) {
            if (previous != null) add(cues, previous, entry.getKey(), String.join("\n", byTime.get(previous)).strip());
            previous = entry.getKey();
        }
        if (previous != null) {
            String last = String.join("\n", byTime.get(previous)).strip();
            if (!last.isEmpty()) cues.add(new Cue(previous, null, last));
        }
        return cues;
    }

    private static long clock(String value) {
        var time = CLOCK.matcher(value);
        if (!time.matches()) return -1;
        long hour = time.group(1) == null ? 0 : Long.parseLong(time.group(1));
        long minute = Long.parseLong(time.group(2));
        if (time.group(1) != null && minute > 59) return -1;
        String fraction = time.group(4) + "00";
        return ((hour * 60 + minute) * 60 + Long.parseLong(time.group(3))) * 1000
                + Integer.parseInt(fraction.substring(0, 3));
    }

    private static String clean(String text) {
        return text.replaceAll("</?[A-Za-z][^>\\n]*>|<\\d[^>\\n]*>", "")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").strip();
    }

    private static void add(List<Cue> cues, long start, long end, String text) {
        if (start >= 0 && end > start && !text.isBlank()) cues.add(new Cue(start, end, text));
    }

    record Cue(long startMs, Long endMs, String text) {
    }
}
