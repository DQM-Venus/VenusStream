package com.venus.stream.media;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class ReaderContent {
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    private static final int MAX_TEXT_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ENTRIES = 10_000;
    private static final int MAX_THUMBNAIL_SOURCE_PIXELS = 64_000_000;
    static final List<String> ENCODINGS = List.of("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030", "Big5", "Shift_JIS");

    private final LibraryFiles files;
    private final MediaIndex index;
    private final Map<String, Archive> archives = new LinkedHashMap<>(16, .75f, true);
    private final Map<String, TextDocument> texts = new LinkedHashMap<>(4, .75f, true);

    ReaderContent(LibraryFiles files, MediaIndex index) {
        this.files = files;
        this.index = index;
    }

    Source source(String id) throws IOException {
        MediaItem item = index.find(id).filter(row -> LibraryFiles.readable(row.format()))
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "找不到这个阅读文件。"));
        Path path;
        try {
            path = files.find(index.findPath(id).orElseThrow()).orElseThrow().path();
        } catch (IOException | java.util.NoSuchElementException exception) {
            throw error(HttpStatus.NOT_FOUND, "阅读文件已移动或不可读。");
        }
        return new Source(item, path, Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis());
    }

    Archive archive(Source source) throws IOException {
        String key = source.key();
        synchronized (archives) {
            Archive cached = archives.get(key);
            if (cached != null) return cached;
        }
        Archive archive = readArchive(source.path());
        synchronized (archives) {
            archives.put(key, archive);
            while (archives.size() > 12) archives.remove(archives.keySet().iterator().next());
        }
        return archive;
    }

    private Archive readArchive(Path path) throws IOException {
        List<Entry> rows = new ArrayList<>();
        Set<String> paths = new HashSet<>();
        Charset encoding;
        try (ZipFile zip = openArchive(path)) {
            // 记录所用字符集，后续按同一方式查找条目。
            encoding = zip instanceof NamedZip named ? named.encoding : StandardCharsets.UTF_8;
            if (zip.size() > MAX_ENTRIES) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "压缩包内文件过多，无法打开。");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                String clean = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
                if (!safePath(clean) || !paths.add(clean)) {
                    throw error(HttpStatus.UNPROCESSABLE_CONTENT, "压缩包包含无效或重复的条目路径。");
                }
                if (ignored(clean)) continue;
                String leaf = clean.substring(clean.lastIndexOf('/') + 1);
                String format = LibraryFiles.extension(leaf);
                String kind = entry.isDirectory() ? "folder" : LibraryFiles.kind(format);
                if (!entry.isDirectory() && kind.equals("video") &&
                        !LibraryFiles.extensions().contains(format)) kind = "file";
                String id = UUID.nameUUIDFromBytes(clean.getBytes(StandardCharsets.UTF_8)).toString();
                rows.add(new Entry(id, clean, leaf, kind, entry.isDirectory() ? 0 : entry.getSize()));
            }
        }
        Comparator<String> names = MediaNames.order();
        rows.sort(Comparator.comparing(Entry::path, (a, b) -> comparePath(a, b, names)).thenComparing(Entry::path));
        List<Entry> pages = rows.stream().filter(e -> e.kind().equals("image")).toList();
        boolean imageArchive = !pages.isEmpty() && rows.stream().allMatch(e ->
                e.kind().equals("image") || e.kind().equals("folder") || e.kind().equals("text")
                        || Set.of("xml", "nfo", "opf").contains(LibraryFiles.extension(e.name())));
        return new Archive(encoding, List.copyOf(rows), pages, imageArchive);
    }

    private static ZipFile openArchive(Path path) throws IOException {
        ZipException problem = null;
        for (Charset encoding : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"), Charset.forName("IBM437"))) {
            try {
                return new NamedZip(path, encoding);
            } catch (ZipException exception) {
                problem = exception;
                String info = String.valueOf(exception.getMessage()).toLowerCase(Locale.ROOT);
                if (info.contains("encrypt")) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这是加密压缩包，当前无法预览。");
                if (!info.contains("name")) break;
            }
        }
        throw error(HttpStatus.UNPROCESSABLE_CONTENT, problem == null ? "压缩包无法读取。" : "压缩包已损坏或格式不受支持。");
    }

    private static final class NamedZip extends ZipFile {
        final Charset encoding;
        NamedZip(Path path, Charset encoding) throws IOException {
            super(path.toFile(), encoding);
            this.encoding = encoding;
        }
    }

    private static boolean safePath(String value) {
        if (value.isBlank() || value.length() > 2048 || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0
                || value.chars().anyMatch(c -> c < 32)) return false;
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }

    private static boolean ignored(String name) {
        return name.equals("__MACOSX") || name.startsWith("__MACOSX/") || name.endsWith("/.DS_Store")
                || name.equals(".DS_Store") || name.equals("Thumbs.db") || name.endsWith("/Thumbs.db");
    }

    private static int comparePath(String a, String b, Comparator<String> names) {
        String[] left = a.split("/");
        String[] right = b.split("/");
        for (int i = 0; i < Math.min(left.length, right.length); i++) {
            int compared = names.compare(left[i], right[i]);
            if (compared != 0) return compared;
        }
        return Integer.compare(left.length, right.length);
    }

    ImageData image(Source source, String pageId, boolean thumbnail) throws IOException {
        byte[] bytes;
        if (source.item().kind().equals("image") && pageId == null) {
            try (var input = Files.newInputStream(source.path())) {
                bytes = bounded(input, Files.size(source.path()), MAX_IMAGE_BYTES, "图片文件过大。");
            }
        } else if (source.item().kind().equals("archive")) {
            Archive archive = archive(source);
            Entry page = pageId == null && thumbnail
                    ? archive.pages().stream().filter(e -> e.name().toLowerCase(Locale.ROOT).startsWith("cover."))
                        .findFirst().orElse(archive.pages().isEmpty() ? null : archive.pages().getFirst())
                    : archive.pages().stream().filter(entry -> entry.id().equals(pageId)).findFirst().orElse(null);
            if (page == null) throw error(HttpStatus.NOT_FOUND, "找不到图片页。");
            try (var zip = new ZipFile(source.path().toFile(), archive.encoding())) {
                var entry = zip.getEntry(page.path());
                if (entry == null) throw error(HttpStatus.CONFLICT, "压缩包已改变，请重新打开。");
                try (var input = zip.getInputStream(entry)) {
                    bytes = bounded(input, entry.getSize(), MAX_IMAGE_BYTES, "此漫画页文件过大。");
                }
            } catch (IOException exception) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这个漫画页无法从压缩包读取。");
            }
        } else throw error(HttpStatus.NOT_FOUND, "找不到图片。");
        String type = imageType(bytes);
        if (type == null) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这张图片已损坏或格式无法读取。");
        if (!thumbnail) return new ImageData(bytes, type);
        byte[] preview = preview(bytes);
        return preview == null ? new ImageData(bytes, type) : new ImageData(preview, "image/jpeg");
    }

    private static String imageType(byte[] bytes) {
        if (bytes.length < 12) return null;
        if ((bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255) return "image/jpeg";
        if ((bytes[0] & 255) == 137 && ascii(bytes, 1, "PNG")) return "image/png";
        if (ascii(bytes, 0, "GIF87a") || ascii(bytes, 0, "GIF89a")) return "image/gif";
        if (ascii(bytes, 0, "RIFF") && ascii(bytes, 8, "WEBP")) return "image/webp";
        return null;
    }

    private static boolean ascii(byte[] bytes, int at, String expected) {
        for (int i = 0; i < expected.length(); i++) if (bytes[at + i] != expected.charAt(i)) return false;
        return true;
    }

    private static byte[] preview(byte[] bytes) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if ((long) width * height > MAX_THUMBNAIL_SOURCE_PIXELS) {
                    throw error(HttpStatus.UNPROCESSABLE_CONTENT, "图片分辨率超出缩略图限制，可打开查看原图。");
                }
                int sample = Math.max(1, Math.max(width, height) / 384);
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(sample, sample, 0, 0);
                var frame = reader.read(0, param);
                double ratio = Math.min(1, 384d / Math.max(frame.getWidth(), frame.getHeight()));
                int tw = Math.max(1, (int) (frame.getWidth() * ratio));
                int th = Math.max(1, (int) (frame.getHeight() * ratio));
                var resized = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
                Graphics2D canvas = resized.createGraphics();
                try {
                    canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    canvas.drawImage(frame, 0, 0, tw, th, null);
                } finally {
                    canvas.dispose();
                }
                var output = new ByteArrayOutputStream();
                ImageIO.write(resized, "jpeg", output);
                return output.toByteArray();
            } catch (IOException exception) {
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这张图片无法解码。");
            } finally {
                reader.dispose();
            }
        }
    }

    TextDocument text(Source source, String encoding) throws IOException {
        if (!source.item().kind().equals("text")) throw error(HttpStatus.NOT_FOUND, "这不是文本文件。");
        if (!encoding.isEmpty() && !ENCODINGS.contains(encoding)) throw error(HttpStatus.BAD_REQUEST, "不支持所选编码。");
        String key = source.key() + ":" + encoding;
        synchronized (texts) {
            TextDocument cached = texts.get(key);
            if (cached != null) return cached;
        }
        byte[] bytes;
        try (var input = Files.newInputStream(source.path())) {
            bytes = bounded(input, Files.size(source.path()), MAX_TEXT_BYTES, "文本文件超过 16 MiB，无法预览。");
        }
        List<String> choices = !encoding.isEmpty() ? List.of(encoding)
                : bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe ? List.of("UTF-16LE")
                : bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff ? List.of("UTF-16BE")
                : List.of("UTF-8", "GB18030");
        for (String name : choices) {
            try {
                String value = Charset.forName(name).newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                if (value.startsWith("\uFEFF")) value = value.substring(1);
                value = value.replace("\r\n", "\n").replace('\r', '\n');
                var document = new TextDocument(value, name, value.codePointCount(0, value.length()));
                synchronized (texts) {
                    texts.put(key, document);
                    while (texts.size() > 3) texts.remove(texts.keySet().iterator().next());
                }
                return document;
            } catch (CharacterCodingException exception) {
                // 继续尝试自动识别列表中的下一种编码。
            }
        }
        throw error(HttpStatus.UNPROCESSABLE_CONTENT, "无法识别文本编码，请手动切换编码。");
    }

    private static byte[] bounded(InputStream input, long size, int limit, String message) throws IOException {
        if (size < 0 || size > limit) throw error(HttpStatus.UNPROCESSABLE_CONTENT, message);
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) throw error(HttpStatus.UNPROCESSABLE_CONTENT, message);
        if (bytes.length != size) throw error(HttpStatus.CONFLICT, "文件读取过程中发生变化，请重新打开。");
        return bytes;
    }

    static ResponseStatusException error(HttpStatus status, String text) {
        return new ResponseStatusException(status, text);
    }

    record Source(MediaItem item, Path path, String revision) {
        String key() { return item.id() + ":" + revision; }
    }
    record Entry(String id, String path, String name, String kind, long sizeBytes) { }
    record Archive(Charset encoding, List<Entry> entries, List<Entry> pages, boolean imageArchive) { }
    record ImageData(byte[] bytes, String type) { }
    record TextDocument(String value, String encoding, int length) { }
}
