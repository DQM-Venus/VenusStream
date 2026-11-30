package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import com.venus.stream.VenusProperties;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.MissingNode;

@Component
class MediaProbe {

    private static final long MAX_PROBE_BYTES = 4 * 1024 * 1024;

    private final VenusProperties properties;
    private final ObjectMapper json;

    MediaProbe(VenusProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    MediaMetadata read(Path file) throws IOException, InterruptedException {
        return read(file, LibraryFiles.mimeType(file));
    }

    MediaMetadata read(Path file, String mimeType) throws IOException, InterruptedException {
        if (mimeType == null) throw new IOException("不支持此媒体格式。");
        return describe(inspect(file, List.of("-show_format", "-show_streams")), mimeType.startsWith("audio/"));
    }

    Long keyframeBefore(Path file, long positionMs) throws IOException, InterruptedException {
        if (positionMs == 0) return 0L;
        double position = positionMs / 1000.0;
        var result = packetAt(file, position);
        double start = result.path("format").path("start_time").asDouble(0);
        if (Math.abs(start) >= .001) result = packetAt(file, position + start);
        var packet = result.path("packets").path(0);
        double pts = packet.path("pts_time").asDouble(Double.NaN);
        if (packet.path("flags").asString("").startsWith("K") && Double.isFinite(pts)) {
            long relative = Math.max(0, Math.round((pts - start) * 1000));
            if (relative <= positionMs) return relative;
        }
        return positionMs <= 12_000 ? 0L : null;
    }

    private JsonNode packetAt(Path file, double seconds) throws IOException, InterruptedException {
        return inspect(file, List.of("-select_streams", "V:0", "-read_intervals",
                String.format(Locale.ROOT, "%.6f%%+#1", seconds), "-show_entries", "packet=pts_time,flags:format=start_time"));
    }

    private JsonNode inspect(Path file, List<String> options) throws IOException, InterruptedException {
        Path output = Files.createTempFile(properties.dataDir().toAbsolutePath(), "probe-", ".json");
        Process process = null;
        try {
            var args = new ArrayList<>(List.of(properties.ffprobe(), "-v", "error", "-protocol_whitelist", "file"));
            args.addAll(options);
            args.addAll(List.of("-of", "json", file.toString()));
            process = new ProcessBuilder(args)
                    .redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(properties.probeTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("媒体探测超时。");
            }
            if (process.exitValue() != 0 || Files.size(output) > MAX_PROBE_BYTES) {
                throw new IOException("无法读取媒体参数。");
            }
            try (var input = Files.newInputStream(output)) {
                return json.readTree(input);
            }
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            Files.deleteIfExists(output);
        }
    }

    private static MediaMetadata describe(JsonNode root, boolean audioFile) throws IOException {
        JsonNode format = root.path("format");
        JsonNode video = null;
        JsonNode firstAudio = null;
        Integer coverStreamIndex = null;
        List<MediaMetadata.Track> audio = new ArrayList<>();
        List<MediaMetadata.Track> subtitles = new ArrayList<>();
        for (JsonNode stream : root.path("streams")) {
            switch (stream.path("codec_type").asString("")) {
                case "video" -> {
                    if (stream.path("disposition").path("attached_pic").asInt(0) == 1) {
                        int index = stream.path("index").asInt(-1);
                        if (coverStreamIndex == null && index >= 0) coverStreamIndex = index;
                    } else if (video == null) {
                        video = stream;
                    }
                }
                case "audio" -> {
                    if (firstAudio == null) firstAudio = stream;
                    audio.add(track(stream));
                }
                case "subtitle" -> subtitles.add(track(stream));
                default -> {
                }
            }
        }
        if ((audioFile && firstAudio == null) || (!audioFile && video == null)) {
            throw new IOException(audioFile ? "文件中没有可识别的音频流。" : "文件中没有可识别的视频流。");
        }
        if (video == null) video = MissingNode.getInstance();
        Double rate = frameRate(text(video, "avg_frame_rate"));
        if (rate == null) {
            rate = frameRate(text(video, "r_frame_rate"));
        }
        Long bitrate = positiveLong(format.path("bit_rate"));
        Double duration = positiveNumber(format.path("duration").asString(""));
        Long size = positiveLong(format.path("size"));
        if (bitrate == null && size != null && duration != null) {
            bitrate = Math.round(size * 8.0 / duration);
        }
        MediaMetadata.AudioDetails audioDetails = audioFile
                ? new MediaMetadata.AudioDetails(text(firstAudio, "codec_name"), parsedInteger(firstAudio, "sample_rate"),
                        audioBitDepth(firstAudio), positiveInteger(firstAudio.path("channels")), coverStreamIndex)
                : null;
        return new MediaMetadata(text(format, "format_name"), duration, text(video, "codec_name"),
                text(video, "profile"), text(video, "pix_fmt"), positiveInteger(video.path("width")),
                positiveInteger(video.path("height")), rate, bitrate, List.copyOf(audio), List.copyOf(subtitles),
                audioDetails, audioFile ? null : coverStreamIndex, text(video, "color_transfer"), MediaMetadata.PROBE_REVISION);
    }

    private static Integer audioBitDepth(JsonNode stream) {
        Integer raw = parsedInteger(stream, "bits_per_raw_sample");
        return raw != null ? raw : parsedInteger(stream, "bits_per_sample");
    }

    private static Integer parsedInteger(JsonNode stream, String field) {
        try {
            int value = Integer.parseInt(stream.path(field).asString(""));
            return value > 0 ? value : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static MediaMetadata.Track track(JsonNode stream) {
        JsonNode tags = stream.path("tags");
        int index = stream.path("index").asInt(-1);
        return new MediaMetadata.Track(text(stream, "codec_name"), text(tags, "language"), text(tags, "title"),
                positiveInteger(stream.path("channels")), index < 0 ? null : index,
                stream.path("disposition").path("default").asInt(0) == 1);
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asString("");
        return value.isBlank() || value.equals("N/A") ? null : value;
    }

    private static Double frameRate(String value) {
        if (value == null) {
            return null;
        }
        int separator = value.indexOf('/');
        if (separator < 0) {
            return positiveNumber(value);
        }
        Double numerator = positiveNumber(value.substring(0, separator));
        Double denominator = positiveNumber(value.substring(separator + 1));
        if (numerator == null || denominator == null) {
            return null;
        }
        double rate = numerator / denominator;
        return Double.isFinite(rate) && rate > 0 ? rate : null;
    }

    private static Double positiveNumber(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) && parsed > 0 ? parsed : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static Long positiveLong(JsonNode node) {
        long value = node.asLong(0);
        return value > 0 ? value : null;
    }

    private static Integer positiveInteger(JsonNode node) {
        int value = node.asInt(0);
        return value > 0 ? value : null;
    }
}
