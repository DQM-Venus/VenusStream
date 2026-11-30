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

/**
 * 阅读器内容服务：统一负责 ZIP/CBZ/EPUB 漫画、单张图片与 TXT/MD 文本的文件读取与解析。
 *
 * <p>架构位置：Spring {@code @Service}，是 {@link ReaderController} 与磁盘之间的唯一通道：Controller
 * 只传 id/版本/页面 id，本类经 {@link MediaIndex} 与 {@link LibraryFiles} 拿到已校验的真实路径，
 * 再完成压缩包枚举、图片解码、文本解码与缩略图生成，把结果以不可变 record 返回。
 *
 * <p>关键取舍：ZIP/CBZ 先枚举并规范化内部条目，纯图片包（或 .cbz）判为漫画连续翻页，混合内容
 * 判为普通压缩包先展示内部目录；所有条目经 safePath 防御 Zip Slip，并按逐段自然序 + 完整路径排序。
 * 文件大小、条目数、图片像素与文本字节都设硬上限，避免超大或畸形文件拖垮内存；压缩包解析结果与
 * 文本解码结果各用 LRU 缓存（键含 revision）复用，文件一变键即失效。
 *
 * <p>编码处理：压缩包条目名依次尝试 UTF-8/GB18030/IBM437；文本按 BOM 判 UTF-16、否则 UTF-8 优先
 * 再回退 GB18030，且可由客户端在 ENCODINGS 白名单内显式切换。页面/条目 id 由内部路径派生 UUID，
 * 不向客户端暴露真实路径。
 */
@Service
final class ReaderContent {
    /** 单张图片/漫画页允许读取的最大字节数（32 MiB）；解码与缩略图前先卡住，防内存暴涨。 */
    private static final int MAX_IMAGE_BYTES = 32 * 1024 * 1024;
    /** 单个文本文件允许读取的最大字节数（16 MiB）；超量直接拒绝预览。 */
    private static final int MAX_TEXT_BYTES = 16 * 1024 * 1024;
    /** 单个压缩包允许的最大条目数（1 万）；防枚举海量条目的 zip 炸弹。 */
    private static final int MAX_ENTRIES = 10_000;
    /** 允许生成缩略图的源图最大像素数（6400 万，约 8000×8000）；超限只可看原图，避免解码超大位图 OOM。 */
    private static final int MAX_THUMBNAIL_SOURCE_PIXELS = 64_000_000;
    /** 客户端可显式选择的文本编码白名单；不在其中的编码请求会被拒绝，解码统一用严格模式。 */
    static final List<String> ENCODINGS = List.of("UTF-8", "UTF-16LE", "UTF-16BE", "GB18030", "Big5", "Shift_JIS");

    /** 路径工具：把相对路径安全解析为库内真实文件。 */
    private final LibraryFiles files;
    /** 媒体索引：由 id 查询 MediaItem 与相对路径。 */
    private final MediaIndex index;
    /** 压缩包解析结果 LRU 缓存：键为 source.key()（id:revision），最多 12 份，文件变化即失效。 */
    private final Map<String, Archive> archives = new LinkedHashMap<>(16, .75f, true);
    /** 文本解码结果 LRU 缓存：键为 id:revision:编码，最多 3 份，避免重复读大文件。 */
    private final Map<String, TextDocument> texts = new LinkedHashMap<>(4, .75f, true);

    /**
     * 构造注入路径工具与媒体索引。
     * @param files 路径解析工具。
     * @param index 媒体索引。
     */
    ReaderContent(LibraryFiles files, MediaIndex index) {
        this.files = files;
        this.index = index;
    }

    /**
     * 把媒体 id 解析为可读的阅读文件 Source（含版本 revision）。
     *
     * @param id 媒体 id。
     * @return Source：含 MediaItem、真实路径与 revision（文件大小:修改时间毫秒）。
     * @throws ResponseStatusException 404：格式不可读、索引缺失、文件已移动或不可读。
     */
    Source source(String id) throws IOException {
        // 只接受 LibraryFiles.readable 判定的图片/压缩包/文本，其余格式直接 404。
        MediaItem item = index.find(id).filter(row -> LibraryFiles.readable(row.format()))
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "找不到这个阅读文件。"));
        Path path;
        try {
            // 由索引相对路径经 LibraryFiles 安全解析出真实文件（含目录穿越与符号链接双重校验）。
            path = files.find(index.findPath(id).orElseThrow()).orElseThrow().path();
        } catch (IOException | java.util.NoSuchElementException exception) {
            throw error(HttpStatus.NOT_FOUND, "阅读文件已移动或不可读。");
        }
        // revision = 文件大小:修改时间(ms)：文件一变即不同，是缓存键与 409 冲突检测的基准。
        return new Source(item, path, Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis());
    }

    /**
     * 取得压缩包的解析结果，命中缓存则直接返回。
     *
     * @param source 阅读文件 Source。
     * @return Archive：条目名编码、排序后条目、图片页列表、是否纯图片漫画包。
     * @throws IOException 压缩包损坏、加密、条目过多或条目路径非法。
     */
    Archive archive(Source source) throws IOException {
        // 缓存键含 revision，文件被替换后旧解析结果自动失效。
        String key = source.key();
        // 用同步块保护非线程安全的 LinkedHashMap；命中即返回，避免重复枚举压缩包。
        synchronized (archives) {
            Archive cached = archives.get(key);
            if (cached != null) return cached;
        }
        // 未命中则解析压缩包，随后写回缓存。
        Archive archive = readArchive(source);
        synchronized (archives) {
            archives.put(key, archive);
            // LRU：accessOrder 的 LinkedHashMap，超过 12 份时淘汰最久未用的一项，限制常驻内存。
            while (archives.size() > 12) archives.remove(archives.keySet().iterator().next());
        }
        return archive;
    }

    /**
     * 枚举压缩包内部条目，规范化路径、分类并判定是否为纯图片漫画包。
     *
     * <p>ZIP/CBZ 判定：逐条做 safePath 与去重，忽略 macOS/Windows 元数据文件；按扩展名分出图片页。
     * 若存在图片且其余条目全是图片/文件夹/文本/常见元数据（xml/nfo/opf），则 imageArchive=true，
     * 由 Controller 判为 comic 连续翻页；否则为混合内容，判为 archive 先展示内部目录。
     *
     * @param source 压缩包对应的文件和索引信息。
     * @return Archive：解析所用编码、排序后的条目、图片页列表、是否纯图片漫画包。
     * @throws IOException 条目过多、路径非法/重复或压缩包损坏。
     */
    private Archive readArchive(Source source) throws IOException {
        List<Entry> rows = new ArrayList<>();
        // 已见过的规范路径集合：配合 safePath 结果做去重，防同名条目互相覆盖。
        Set<String> paths = new HashSet<>();
        Charset encoding;
        // openArchive 依次尝试 UTF-8/GB18030/IBM437 解码条目名，返回记录所用编码的 ZipFile。
        try (ZipFile zip = openArchive(source.path())) {
            // 记录所用字符集，后续按同一方式查找条目。
            // 实际生效的条目名编码随 Archive 返回，image() 再用它打开同一压缩包，避免中文名 getEntry 查不到。
            encoding = zip instanceof NamedZip named ? named.encoding : StandardCharsets.UTF_8;
            // 条目数上限：先卡住再枚举，防 zip 炸弹。
            if (zip.size() > MAX_ENTRIES) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "压缩包内文件过多，无法打开。");
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                // 目录条目去掉末尾斜杠，统一成无尾斜杠的规范路径。
                String clean = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
                // safePath 防 Zip Slip（..、绝对路径、反斜杠、控制字符）；paths 去重防同名条目。
                if (!safePath(clean) || !paths.add(clean)) {
                    throw error(HttpStatus.UNPROCESSABLE_CONTENT, "压缩包包含无效或重复的条目路径。");
                }
                // 跳过 __MACOSX、.DS_Store、Thumbs.db 等系统元数据，不当作可展示内容。
                if (ignored(clean)) continue;
                // 取路径末段作显示名，并用其扩展名判定类型。
                String leaf = clean.substring(clean.lastIndexOf('/') + 1);
                String format = LibraryFiles.extension(leaf);
                // 目录标 folder，其余按扩展名分类；未知视频扩展名降级为普通 file。
                String kind = entry.isDirectory() ? "folder" : LibraryFiles.kind(format);
                if (!entry.isDirectory() && kind.equals("video") &&
                        !LibraryFiles.extensions().contains(format)) kind = "file";
                // 条目 id 由规范路径派生 UUID：稳定、不含真实路径，前端/Android 据此请求页面。
                String id = UUID.nameUUIDFromBytes(clean.getBytes(StandardCharsets.UTF_8)).toString();
                rows.add(new Entry(id, clean, leaf, kind, entry.isDirectory() ? 0 : entry.getSize()));
            }
            if (source.item().format().equals("epub")) return EpubComic.read(zip, encoding, rows);
        }
        Comparator<String> names = MediaNames.order();
        // 按「逐段自然序 + 完整路径」排序，保证漫画页顺序符合文件名直觉且稳定可复现。
        rows.sort(Comparator.comparing(Entry::path, (a, b) -> comparePath(a, b, names)).thenComparing(Entry::path));
        // 图片条目即漫画页，供翻页与封面缩略图使用。
        List<Entry> pages = rows.stream().filter(e -> e.kind().equals("image")).toList();
        // 纯图片包判定：有图片且其余仅为图片/文件夹/文本/元数据 → comic；混合内容 → archive 展示目录。
        boolean imageArchive = !pages.isEmpty() && rows.stream().allMatch(e ->
                e.kind().equals("image") || e.kind().equals("folder") || e.kind().equals("text")
                        || Set.of("xml", "nfo", "opf").contains(LibraryFiles.extension(e.name())));
        Entry cover = pages.stream().filter(e -> e.name().toLowerCase(Locale.ROOT).startsWith("cover."))
                .findFirst().orElse(pages.isEmpty() ? null : pages.getFirst());
        return new Archive(encoding, List.copyOf(rows), pages, imageArchive, cover);
    }

    /**
     * 用多种编码尝试打开 ZIP，处理条目名的中文/历史编码，并把生效编码记入 NamedZip。
     *
     * @param path 压缩包路径。
     * @return 成功打开的 ZipFile（NamedZip 携带其编码）。
     * @throws ResponseStatusException 422：加密包、损坏包或格式不受支持。
     */
    private static ZipFile openArchive(Path path) throws IOException {
        ZipException problem = null;
        // 依次尝试 UTF-8、GB18030（中文 Windows 压缩包）、IBM437（传统 ZIP）；仅当异常信息含 name 才换编码重试。
        for (Charset encoding : List.of(StandardCharsets.UTF_8, Charset.forName("GB18030"), Charset.forName("IBM437"))) {
            try {
                return new NamedZip(path, encoding);
            } catch (ZipException exception) {
                problem = exception;
                // 把异常信息转小写，据关键字区分「加密」「条目名编码错误」「其它损坏」。
                String info = String.valueOf(exception.getMessage()).toLowerCase(Locale.ROOT);
                // 加密包无法预览，明确 422 告知用户，不再尝试其它编码。
                if (info.contains("encrypt")) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这是加密压缩包，当前无法预览。");
                // 非「条目名编码」类错误（如结构损坏）无需换编码重试，直接跳出。
                if (!info.contains("name")) break;
            }
        }
        // 全部编码都失败：区分「从未尝试」与「尝试后仍失败」给不同提示。
        throw error(HttpStatus.UNPROCESSABLE_CONTENT, problem == null ? "压缩包无法读取。" : "压缩包已损坏或格式不受支持。");
    }

    /** 记录打开 ZIP 时所用条目名编码的 ZipFile 子类，供后续 getEntry 用同一编码查找条目。 */
    private static final class NamedZip extends ZipFile {
        final Charset encoding;
        NamedZip(Path path, Charset encoding) throws IOException {
            super(path.toFile(), encoding);
            this.encoding = encoding;
        }
    }

    /**
     * 校验压缩包内部条目路径是否安全，防御 Zip Slip 与路径穿越。
     *
     * <p>拒绝：空白、超长（>2048）、含反斜杠（Windows 分隔符）、含冒号（盘符/绝对路径）、
     * 控制字符，以及按 / 拆分后的空段、. 与 .. 段；只接受逐级均为普通名称的相对路径。
     *
     * @param value 规范化后的条目路径（目录已去尾斜杠）。
     * @return 合法返回 true；否则 false，由 readArchive 以 422 拒绝整个压缩包。
     */
    private static boolean safePath(String value) {
        // 反斜杠与冒号一并拒绝：前者防 Windows 分隔符绕过，后者挡住 C: 之类绝对路径；控制字符防注入。
        if (value.isBlank() || value.length() > 2048 || value.indexOf('\\') >= 0 || value.indexOf(':') >= 0
                || value.chars().anyMatch(c -> c < 32)) return false;
        // 用 -1 保留末尾空段：逐段拒绝空、.、..，杜绝 ../ 与 // 形式的穿越。
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }

    /**
     * 判断是否为应忽略的系统元数据条目（macOS 资源叉、Finder/Windows 缩略图缓存）。
     *
     * @param name 规范化条目路径。
     * @return 属于元数据返回 true。
     */
    private static boolean ignored(String name) {
        return name.equals("__MACOSX") || name.startsWith("__MACOSX/") || name.endsWith("/.DS_Store")
                || name.equals(".DS_Store") || name.equals("Thumbs.db") || name.endsWith("/Thumbs.db");
    }

    /**
     * 按路径逐段比较（使用自然名称排序），深度浅者在前，用于漫画页与目录的稳定排序。
     *
     * @param a 路径 A。
     * @param b 路径 B。
     * @param names 名称比较器，来自 MediaNames.order()。
     * @return 负/零/正表示 A 小于/等于/大于 B。
     */
    private static int comparePath(String a, String b, Comparator<String> names) {
        String[] left = a.split("/");
        String[] right = b.split("/");
        for (int i = 0; i < Math.min(left.length, right.length); i++) {
            int compared = names.compare(left[i], right[i]);
            if (compared != 0) return compared;
        }
        return Integer.compare(left.length, right.length);
    }

    /**
     * 读取图片或漫画页字节，必要时生成缩略图。
     *
     * <p>单张图片（pageId 为 null）直接读文件；压缩包按 pageId 在合法 pages 里查找，thumbnail 且
     * pageId 为 null 时优先取封面、否则取首页。所有读取经 bounded 卡住 MAX_IMAGE_BYTES，
     * 再用文件头识别类型；损坏或未识别格式返回 422。缩略图走 preview 做子采样与等比缩放（长边 384），
     * 生成失败则回退原图。
     *
     * @param source 阅读文件 Source。
     * @param pageId 页面 UUID；单张图片传 null，漫画缩略图传 null 时自动挑封面。
     * @param thumbnail 是否生成缩略图。
     * @return ImageData：图片字节与 MIME 类型（缩略图固定 image/jpeg）。
     * @throws ResponseStatusException 404/409/422：页面不存在、压缩包已变、文件过大/损坏或无法解码。
     */
    ImageData image(Source source, String pageId, boolean thumbnail) throws IOException {
        byte[] bytes;
        // 单张图片：直接读文件字节，bounded 卡住 32 MiB 上限。
        if (source.item().kind().equals("image") && pageId == null) {
            try (var input = Files.newInputStream(source.path())) {
                bytes = bounded(input, Files.size(source.path()), MAX_IMAGE_BYTES, "图片文件过大。");
            }
        // 压缩包：先取解析结果，再在合法 pages 中定位页面。
        } else if (source.item().kind().equals("archive")) {
            Archive archive = archive(source);
            // 封面使用解析结果；翻页只允许访问清单中列出的图片。
            Entry page = pageId == null && thumbnail
                    ? archive.cover()
                    : archive.pages().stream().filter(entry -> entry.id().equals(pageId)).findFirst().orElse(null);
            // 未找到页面（无图片或 pageId 伪造）一律 404。
            if (page == null) throw error(HttpStatus.NOT_FOUND, "找不到图片页。");
            // 用 readArchive 记录的同一编码重新打开压缩包，保证中文条目名 getEntry 能命中。
            try (var zip = new ZipFile(source.path().toFile(), archive.encoding())) {
                var entry = zip.getEntry(page.path());
                // 条目在解析后被删/改名 → 409 提示重新打开（revision 已变）。
                if (entry == null) throw error(HttpStatus.CONFLICT, "压缩包已改变，请重新打开。");
                // 以条目声明大小为基准读取并校验，防解压炸弹与读取中途文件变化。
                try (var input = zip.getInputStream(entry)) {
                    bytes = bounded(input, entry.getSize(), MAX_IMAGE_BYTES, "此漫画页文件过大。");
                }
            } catch (IOException exception) {
                // 压缩包读取异常统一转 422，不暴露底层 IO 细节。
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这个漫画页无法从压缩包读取。");
            }
        } else throw error(HttpStatus.NOT_FOUND, "找不到图片。");
        // 按文件魔数识别 JPEG/PNG/GIF/WEBP，未知或损坏返回 null。
        String type = imageType(bytes);
        if (type == null) throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这张图片已损坏或格式无法读取。");
        // 原图模式：校验通过即原样返回；缩略图才继续走 preview。
        if (!thumbnail) return new ImageData(bytes, type);
        // 生成缩略图（子采样 + 等比缩放）；无合适 reader 或不支持时返回 null。
        byte[] preview = preview(bytes);
        // 缩略图生成失败则回退原图，保证端点始终有可显示的图片。
        return preview == null ? new ImageData(bytes, type) : new ImageData(preview, "image/jpeg");
    }

    /**
     * 按文件头魔数识别图片类型（JPEG/PNG/GIF/WEBP），用于设置响应 Content-Type。
     *
     * @param bytes 图片字节（至少 12 字节）。
     * @return MIME 字符串；无法识别返回 null。
     */
    private static String imageType(byte[] bytes) {
        // 少于 12 字节不足以容纳 WEBP 的 RIFF....WEBP 头，直接判为无法识别。
        if (bytes.length < 12) return null;
        if ((bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255) return "image/jpeg";
        if ((bytes[0] & 255) == 137 && ascii(bytes, 1, "PNG")) return "image/png";
        if (ascii(bytes, 0, "GIF87a") || ascii(bytes, 0, "GIF89a")) return "image/gif";
        if (ascii(bytes, 0, "RIFF") && ascii(bytes, 8, "WEBP")) return "image/webp";
        return null;
    }

    /** 逐字节比较指定偏移处是否与期望的 ASCII 串相同，供 imageType 校验魔数子串。 */
    private static boolean ascii(byte[] bytes, int at, String expected) {
        for (int i = 0; i < expected.length(); i++) if (bytes[at + i] != expected.charAt(i)) return false;
        return true;
    }

    /**
     * 生成缩略图：先按源图像素上限拦截超大图，再子采样读取、等比缩放到长边不超过 384 并编码 JPEG。
     *
     * <p>长图/超高分辨率图用 setSourceSubsampling 降低解码开销，避免把整张巨图解进内存；
     * 像素乘积超过 MAX_THUMBNAIL_SOURCE_PIXELS 时拒绝并提示查看原图，防止 OOM。
     *
     * @param bytes 原图字节。
     * @return 缩略图 JPEG 字节；无可用 ImageReader 时返回 null（调用方回退原图）。
     * @throws ResponseStatusException 422：分辨率超限或图片无法解码。
     */
    private static byte[] preview(byte[] bytes) throws IOException {
        // 用内存缓存流供 ImageIO 探测格式；ByteArrayInputStream 避免产生临时文件。
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            // 按内容而非扩展名挑选 ImageReader；无匹配返回 null 让调用方回退原图。
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            var reader = readers.next();
            try {
                // 允许仅向前搜索并忽略元数据，便于读取多帧或带 profile 图片的首帧。
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                // 超大图保护：用 long 计算像素乘积防溢出，超过 6400 万像素直接拒绝，避免解码 OOM。
                if ((long) width * height > MAX_THUMBNAIL_SOURCE_PIXELS) {
                    throw error(HttpStatus.UNPROCESSABLE_CONTENT, "图片分辨率超出缩略图限制，可打开查看原图。");
                }
                // 子采样步长：长边每 384 像素取 1，先降采样再读取，显著降低巨图/长图的解码内存。
                int sample = Math.max(1, Math.max(width, height) / 384);
                var param = reader.getDefaultReadParam();
                // 横纵设置相同子采样，保证缩放比例不失真。
                param.setSourceSubsampling(sample, sample, 0, 0);
                // 读取第 0 帧（动图取首帧）。
                var frame = reader.read(0, param);
                // 只缩小不放大：比例 ≤1，把长边压到 384 以内。
                double ratio = Math.min(1, 384d / Math.max(frame.getWidth(), frame.getHeight()));
                // 目标宽高至少 1 像素，避免极小图算出 0。
                int tw = Math.max(1, (int) (frame.getWidth() * ratio));
                int th = Math.max(1, (int) (frame.getHeight() * ratio));
                // RGB 三通道输出：JPEG 不支持透明通道，避免 ARGB 写入异常。
                var resized = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
                Graphics2D canvas = resized.createGraphics();
                try {
                    // 双线性插值，缩略图边缘更平滑。
                    canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    canvas.drawImage(frame, 0, 0, tw, th, null);
                } finally {
                    canvas.dispose();
                }
                var output = new ByteArrayOutputStream();
                // 编码成 JPEG 字节返回，Content-Type 固定 image/jpeg。
                ImageIO.write(resized, "jpeg", output);
                return output.toByteArray();
            } catch (IOException exception) {
                // 解码失败统一转 422；finally 中 reader.dispose() 释放解码资源。
                throw error(HttpStatus.UNPROCESSABLE_CONTENT, "这张图片无法解码。");
            } finally {
                reader.dispose();
            }
        }
    }

    /**
     * 读取并解码文本，返回全文、生效编码与总码点数；命中缓存则直接返回。
     *
     * <p>编码探测与可调编码：客户端可在 ENCODINGS 白名单内显式指定；否则按 BOM 判 UTF-16LE/BE，
     * 再依次严格尝试 UTF-8、GB18030。解码统一去 BOM、把 CRLF/CR 归一为 LF，并以码点数计长度，
     * 供 Controller 做分页。结果按 id:revision:编码 缓存（最多 3 份），文件变化即失效。
     *
     * @param source 阅读文件 Source。
     * @param encoding 客户端指定编码名，空串表示自动探测。
     * @return TextDocument：正文、生效编码、总码点数。
     * @throws ResponseStatusException 400：编码不在白名单；404：非文本；422：文件过大或所有候选编码均失败。
     */
    TextDocument text(Source source, String encoding) throws IOException {
        // 仅文本文件可读，其余类型 404。
        if (!source.item().kind().equals("text")) throw error(HttpStatus.NOT_FOUND, "这不是文本文件。");
        // 显式编码必须在白名单内，防止任意 Charset 名或非法取值。
        if (!encoding.isEmpty() && !ENCODINGS.contains(encoding)) throw error(HttpStatus.BAD_REQUEST, "不支持所选编码。");
        // 缓存键含 revision 与编码：文件变化或切换编码都会命中不同条目。
        String key = source.key() + ":" + encoding;
        synchronized (texts) {
            TextDocument cached = texts.get(key);
            if (cached != null) return cached;
        }
        byte[] bytes;
        try (var input = Files.newInputStream(source.path())) {
            // 最多读 16 MiB，超量拒绝；bounded 同时校验读取长度与声明大小一致。
            bytes = bounded(input, Files.size(source.path()), MAX_TEXT_BYTES, "文本文件超过 16 MiB，无法预览。");
        }
        // 候选编码：显式指定则只试它；否则按 BOM 判 UTF-16LE/BE，或 UTF-8 → GB18030 依次尝试。
        List<String> choices = !encoding.isEmpty() ? List.of(encoding)
                : bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe ? List.of("UTF-16LE")
                : bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff ? List.of("UTF-16BE")
                : List.of("UTF-8", "GB18030");
        // 依次尝试候选编码，第一个能严格解码成功的即为生效编码。
        for (String name : choices) {
            try {
                // 严格解码：遇非法/不可映射字节抛 CharacterCodingException，以便换下一种编码而非产出乱码。
                String value = Charset.forName(name).newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
                // 去掉文本开头 BOM，避免它占掉首个码点或显示成乱码。
                if (value.startsWith("\uFEFF")) value = value.substring(1);
                // 统一换行符为 LF，保证分页偏移稳定。
                value = value.replace("\r\n", "\n").replace('\r', '\n');
                // 长度按 Unicode 码点计，配合 Controller 的 offsetByCodePoints 正确处理增补字符。
                var document = new TextDocument(value, name, value.codePointCount(0, value.length()));
                synchronized (texts) {
                    texts.put(key, document);
                    // LRU：文本缓存最多 3 份，淘汰最久未用的一项，限制大文本常驻内存。
                    while (texts.size() > 3) texts.remove(texts.keySet().iterator().next());
                }
                return document;
            } catch (CharacterCodingException exception) {
                // 继续尝试自动识别列表中的下一种编码。
            }
        }
        // 所有候选编码都失败：提示用户手动切换编码（前端可传 ENCODINGS 中其它值重试）。
        throw error(HttpStatus.UNPROCESSABLE_CONTENT, "无法识别文本编码，请手动切换编码。");
    }

    /**
     * 带上限地读取文件字节：先校验声明大小，再多读 1 字节判断是否超限，并核对实际读取长度。
     *
     * @param input 输入流。
     * @param size 声明大小（字节）。
     * @param limit 允许的最大字节数。
     * @param message 超限时返回给用户的错误文案。
     * @return 读到的字节数组。
     * @throws ResponseStatusException 422：大小超限；409：读取长度与声明不符（文件在读取中变化）。
     */
    static byte[] bounded(InputStream input, long size, int limit, String message) throws IOException {
        // 先按声明大小拦截，负数或超限直接拒绝，避免打开超大文件。
        if (size < 0 || size > limit) throw error(HttpStatus.UNPROCESSABLE_CONTENT, message);
        // 多读 1 字节用于判定是否超限，不把整个文件读入内存。
        byte[] bytes = input.readNBytes(limit + 1);
        // 实读超过上限即拒绝。
        if (bytes.length > limit) throw error(HttpStatus.UNPROCESSABLE_CONTENT, message);
        // 读取长度与声明不一致说明文件在读取中被改写，返回 409 让前端重新打开。
        if (bytes.length != size) throw error(HttpStatus.CONFLICT, "文件读取过程中发生变化，请重新打开。");
        return bytes;
    }

    /** 统一构造带状态码与中文提示的 ResponseStatusException，供本类与 ReaderController 复用。 */
    static ResponseStatusException error(HttpStatus status, String text) {
        return new ResponseStatusException(status, text);
    }

    /**
     * 阅读文件源：媒体条目、真实路径、版本 revision（大小:修改时间毫秒）。
     * key() 返回 id:revision 作为缓存键，文件一变即失效。
     */
    record Source(MediaItem item, Path path, String revision) {
        /** 缓存键：id + revision，保证文件内容变化后旧缓存不再命中。 */
        String key() { return item.id() + ":" + revision; }
    }
    /** 压缩包条目：派生 UUID、规范路径、显示名、类别、字节大小（目录为 0）。 */
    record Entry(String id, String path, String name, String kind, long sizeBytes) { }
    /** 压缩包解析结果：条目名编码、展示条目、图片页列表、是否使用漫画模式及封面。 */
    record Archive(Charset encoding, List<Entry> entries, List<Entry> pages, boolean imageArchive, Entry cover) { }
    /** 图片数据：字节与 MIME 类型（缩略图为 image/jpeg）。 */
    record ImageData(byte[] bytes, String type) { }
    /** 文本文档：解码后正文、生效编码、总码点数。 */
    record TextDocument(String value, String encoding, int length) { }
}
