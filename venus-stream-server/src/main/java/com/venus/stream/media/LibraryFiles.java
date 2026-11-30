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

/**
 * 媒体文件路径与类型工具：解析媒体根目录、按扩展名判定 MIME 类型，并安全地把相对路径解析为真实文件。
 * 处于基础设施层，被扫描、上传、播放与维护等几乎所有需要访问磁盘的组件复用；
 * 类型判定完全基于内部静态白名单（音频/视频/图片/压缩包/文本），不接受用户提供的扩展名集合。
 * 安全设计是关键：find 采用 resolve + normalize + startsWith 过滤目录穿越，再用 toRealPath
 * 二次校验防止符号链接逃逸出媒体库；只有两步都落在根目录内且为可读普通文件才返回。
 * 之所以把扩展名白名单拼进 SQL（audiovisualSql/videoSql）而不参数化，是因为这些值全部来自
 * 内部枚举、不含用户输入，拼接安全且能让查询条件复用；动态 IN 占位符则用于音频分支以适配可变个数。
 */
@Component
public class LibraryFiles {

    /** 音频扩展名 → MIME 白名单；键为不含点的小写扩展名。 */
    private static final Map<String, String> AUDIO_TYPES = Map.of(
            "wav", "audio/wav",
            "mp3", "audio/mpeg",
            "flac", "audio/flac",
            "m4a", "audio/mp4",
            "aac", "audio/aac",
            "ogg", "audio/ogg",
            "oga", "audio/ogg",
            "opus", "audio/ogg");
    /** 视频扩展名 → MIME 白名单；扫描与检索的「音视频」范围由此与音频表合并得出。 */
    private static final Map<String, String> VIDEO_TYPES = Map.ofEntries(
            Map.entry("mp4", "video/mp4"), Map.entry("mkv", "video/x-matroska"),
            Map.entry("mov", "video/quicktime"), Map.entry("m4v", "video/mp4"), Map.entry("webm", "video/webm"),
            Map.entry("ts", "video/mp2t"), Map.entry("mts", "video/mp2t"), Map.entry("m2ts", "video/mp2t"),
            Map.entry("avi", "video/x-msvideo"), Map.entry("mpg", "video/mpeg"), Map.entry("mpeg", "video/mpeg"));
    /** 图片扩展名 → MIME 白名单；此类及压缩包/文本无需 FFprobe 探测。 */
    private static final Map<String, String> IMAGE_TYPES = Map.of("jpg", "image/jpeg", "jpeg", "image/jpeg",
            "png", "image/png", "webp", "image/webp", "gif", "image/gif");
    /** 压缩包与漫画扩展名集合，可直接交给阅读器。 */
    private static final Set<String> ARCHIVE_TYPES = Set.of("zip", "cbz", "epub");
    /** 纯文本扩展名集合，按 text/plain 处理，可直接读取。 */
    private static final Set<String> TEXT_TYPES = Set.of("txt", "md", "log");

    /** 全局配置，提供媒体根目录路径。 */
    private final VenusProperties properties;

    /**
     * 构造路径工具。
     * @param properties 全局配置（提供 mediaRoot）
     */
    public LibraryFiles(VenusProperties properties) {
        this.properties = properties;
    }

    /**
     * 解析并返回媒体根目录的真实路径，同时确认其存在且为可读目录。
     * 用 toRealPath 固定真实路径，抵御符号链接与相对路径歧义；配置缺失或目录不可读时抛 IOException。
     * @return 媒体根目录的真实路径
     * @throws IOException 未配置视频目录或目录不可读
     */
    Path root() throws IOException {
        if (properties.mediaRoot() == null) {
            throw new IOException("请配置视频目录。");
        }
        // toRealPath 得到规范化的真实路径，后续 startsWith 校验才有意义。
        Path root = properties.mediaRoot().toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("视频目录不可读。");
        }
        return root;
    }

    /**
     * 把用户给出的相对路径安全地解析为库内真实文件，返回其路径、大小与 MIME 类型。
     * 依次做：拒绝绝对路径与不支持的扩展名 → resolve+normalize 后 startsWith 过滤目录穿越 →
     * toRealPath 再次校验防止符号链接逃逸 → 必须是可读普通文件；任一不满足返回空。
     * @param relativePath 相对媒体根目录的路径，不得为绝对路径
     * @return 命中则返回 MediaFile，否则 Optional.empty()
     * @throws IOException 读取根目录或文件属性失败
     */
    Optional<MediaFile> find(String relativePath) throws IOException {
        Path root = root();
        Path relative = Path.of(relativePath);
        String type = mimeType(relative);
        // 拒绝带根部分的绝对路径，以及扩展名不在白名单内的文件。
        if (relative.getRoot() != null || type == null) {
            return Optional.empty();
        }
        // resolve 拼接后 normalize 消除 .. 与 . ，得到词法上的规范路径。
        Path candidate = root.resolve(relative).normalize();
        // 第一重校验：词法层面必须仍在根目录下，挡住 ../ 形式的目录穿越。
        if (!candidate.startsWith(root)) {
            return Optional.empty();
        }
        // 解析符号链接得到真实路径；若不存在会抛 NoSuchFileException 由调用方处理。
        Path actual = candidate.toRealPath();
        // 第二重校验：真实路径也必须在根内，防止符号链接指向库外造成逃逸。
        if (!actual.startsWith(root)) {
            return Optional.empty();
        }
        // 读取真实文件属性，确认是普通文件且可读，排除目录、设备与无权限文件。
        BasicFileAttributes attributes = Files.readAttributes(actual, BasicFileAttributes.class);
        if (!attributes.isRegularFile() || !Files.isReadable(actual)) {
            return Optional.empty();
        }
        // 仅返回已通过两重校验的真实路径，调用方可安全据此读取文件。
        return Optional.of(new MediaFile(actual, attributes.size(), type));
    }

    /**
     * 按扩展名返回 MIME 类型：优先音视频，其次压缩包/文本，最后图片；都不命中返回 null。
     * 返回值同时充当「是否为受支持媒体文件」的判据（null 表示不纳入扫描/播放）。
     * @param path 文件路径
     * @return MIME 字符串，或 null 表示扩展名不受支持
     */
    static String mimeType(Path path) {
        String extension = extension(path);
        String av = AUDIO_TYPES.getOrDefault(extension, VIDEO_TYPES.get(extension));
        if (av != null) return av;
        if (extension.equals("epub")) return "application/epub+zip";
        if (ARCHIVE_TYPES.contains(extension)) return "application/zip";
        if (TEXT_TYPES.contains(extension)) return "text/plain";
        return IMAGE_TYPES.get(extension);
    }

    /**
     * 取路径末段文件名的扩展名（委托给字符串重载）。
     * @param path 路径，可能为根或空路径
     * @return 小写扩展名（不含点），无文件名或无扩展名时返回空串
     */
    static String extension(Path path) {
        Path file = path.getFileName();
        return file == null ? "" : extension(file.toString());
    }

    /**
     * 取文件名的小写扩展名（不含点）；无点或点在首位时返回空串。
     * 用 Locale.ROOT 做小写转换，避免土耳其语等区域的大小写特例影响白名单匹配。
     * @param name 文件名
     * @return 小写扩展名或空串
     */
    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /**
     * 由格式（扩展名）推导展示类型：音频/图片/压缩包/文本，其余一律归为 video。
     * 默认 video 使未知或未探测到的格式仍按视频处理，避免界面出现空类型。
     * @param format 扩展名或格式值，可为 null
     * @return 类型字符串 audio/image/archive/text/video
     */
    static String kind(String format) {
        if (format != null) {
            if (AUDIO_TYPES.containsKey(format)) return "audio";
            if (IMAGE_TYPES.containsKey(format)) return "image";
            if (ARCHIVE_TYPES.contains(format)) return "archive";
            if (TEXT_TYPES.contains(format)) return "text";
        }
        return "video";
    }

    /**
     * 判断某格式是否可被直接读取（图片/压缩包/文本），无需调用 FFprobe 探测。
     * 该结果被 MediaIndex.hasCurrentMetadata 与 save 用来决定 probe_status 与缓存复用逻辑。
     * @param format 扩展名，可为 null
     * @return true 表示无需探测即可直接读取
     */
    static boolean readable(String format) {
        return format != null && (IMAGE_TYPES.containsKey(format) || ARCHIVE_TYPES.contains(format) || TEXT_TYPES.contains(format));
    }

    /**
     * 生成「音视频格式」SQL 条件：column IN ('a','b',...)。
     * 值来自内部白名单 extensions()（视频并音频后排序），不含用户输入，拼接无注入风险。
     * @param column 要约束的列名（内部传入，如 format）
     * @return 可直接拼入 WHERE 的 IN 条件
     */
    static String audiovisualSql(String column) {
        // 排序后的扩展名拼接，保证生成的 SQL 稳定可复现；全部为代码内常量。
        return column + " IN ('" + String.join("','", extensions()) + "')";
    }

    /**
     * 生成「仅视频格式」SQL 条件，用于目录列表排除音频。
     * 同样由内部 VIDEO_TYPES 键集拼接，无注入风险。
     * @param column 列名（内部传入）
     * @return 视频格式的 IN 条件
     */
    static String videoSql(String column) {
        return column + " IN ('" + String.join("','", VIDEO_TYPES.keySet()) + "')";
    }

    /**
     * 返回音频扩展名集合，供动态 IN 占位符的参数绑定使用。
     * @return 不可变的音频扩展名集合
     */
    static Set<String> audioExtensions() {
        return AUDIO_TYPES.keySet();
    }

    /**
     * 返回视频与音频扩展名的合并、排序后的列表，用作音视频 SQL 条件的取值来源。
     * 此处 sorted 为字典序以保证 SQL 文本稳定；中文标题的自然排序另由 MediaNames.order() 提供。
     * @return 排序后的音视频扩展名列表
     */
    static java.util.List<String> extensions() {
        return java.util.stream.Stream.concat(VIDEO_TYPES.keySet().stream(), AUDIO_TYPES.keySet().stream()).sorted().toList();
    }

    /** 已通过安全校验的媒体文件：真实路径、大小（字节）与 MIME 类型。 */
    record MediaFile(Path path, long size, String mimeType) {
    }
}
