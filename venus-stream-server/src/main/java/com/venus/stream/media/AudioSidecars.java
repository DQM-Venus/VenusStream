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

/**
 * 为音频文件查找同目录或专辑 script 目录下的外挂字幕/歌词，产出可展示的轨道列表。
 *
 * <p>架构位置：无状态静态工具类，被 {@link AudioController} 调用——context 端点用它列出字幕轨、
 * caption 端点用它把 trackId 映射到真实文件路径；配合 {@link CaptionParser} 完成读取与解析。
 * 依赖 {@link LibraryFiles} 提供的媒体库根 root 做边界约束，自身不访问数据库。
 *
 * <p>命名与优先级：同目录优先于专辑 script 目录；文件按「精确匹配（音轨名.wav.vtt，rank 0）」优先于
 * 「文件名前缀匹配（音轨.vtt / 音轨.zh-CN.srt，rank 1）」，同优先级内 vtt>srt>ass>lrc，再按名称
 * 排序；最后按 格式:语言 去重，每种语言只保留最优的一个文件。语言标签须匹配 LANGUAGE 正则，
 * 避免把任意后缀误当语言。
 *
 * <p>取舍：外挂字幕是可有可无的增强，目录不可读、符号链接逃逸或单文件损坏都静默降级为空，
 * 绝不因字幕问题中断音频播放；所有候选都需通过 NOFOLLOW_LINKS、toRealPath 与大小上限校验，
 * 防止读到库外文件或超大字幕。轨道 id 用路径的 UUID 派生，稳定且不含真实路径。
 */
final class AudioSidecars {

    /** 支持的外挂字幕扩展名（小写）；列表顺序即同优先级内的取舍顺序 vtt>srt>ass>lrc。 */
    private static final List<String> FORMATS = List.of("vtt", "srt", "ass", "lrc");
    /** 语言标签正则：2-3 字母主标签，可带若干 -/_ 连接的子标签（如 zh-CN、en_us），用于校验文件名后缀是否为合法语言。 */
    private static final Pattern LANGUAGE = Pattern.compile("[a-z]{2,3}(?:[-_][a-z0-9]{2,8})*");
    /** 专辑封面插画目录名；与 SCRIPT 任一存在即把该目录视为专辑根，供 album 向上回溯。 */
    static final String ILLUSTRATIONS = "封面插画";
    /** 专辑级字幕/文稿目录名；同目录找不到字幕时到此目录查找 txt 脚本（内容须为 VTT）。 */
    private static final String SCRIPT = "script";

    /** 工具类不允许实例化。 */
    private AudioSidecars() {
    }

    /**
     * 从音频所在目录向上回溯，找到最近的「专辑根」：含封面插画或 script 子目录的目录。
     *
     * @param directory 起始目录（音频所在目录）。
     * @param root 媒体库根，回溯不得越出它，防止逃逸到库外目录。
     * @return 命中的专辑根；找不到返回 Optional.empty()。
     */
    static Optional<Path> album(Path directory, Path root) {
        // 逐级向上（getParent）回溯，且始终用 startsWith(root) 把范围约束在媒体库内。
        for (Path current = directory; current != null && current.startsWith(root); current = current.getParent()) {
            if (safeDirectory(current.resolve(ILLUSTRATIONS)) || safeDirectory(current.resolve(SCRIPT))) {
                return Optional.of(current);
            }
        }
        return Optional.empty();
    }

    /**
     * 列出某音频可用的外挂字幕：优先同目录，找不到再回退到专辑 script 目录。
     *
     * @param media 音频文件路径。
     * @param root 媒体库根，用于约束 album 的回溯边界。
     * @return 按优先级排序并去重后的字幕文件列表；找不到返回空列表。
     */
    static List<CaptionFile> captions(Path media, Path root) {
        String filename = media.getFileName().toString();
        String full = filename.toLowerCase(Locale.ROOT);
        // full=完整小写文件名（含扩展名，如 song.wav），base=去掉最后扩展名（song）；分别用于精确匹配与前缀匹配。
        String base = full.substring(0, full.lastIndexOf('.'));
        // 先扫音频同目录（script=false）；命中即返回，不再回退，保证同名外挂字幕优先级最高。
        List<CaptionFile> nearby = in(media.getParent(), full, base, false);
        if (!nearby.isEmpty()) return nearby;
        // 同目录无字幕时，回溯到专辑根的 script 目录找 txt 文稿（script=true，内容须为 VTT）。
        return album(media.getParent(), root)
                .map(folder -> in(folder.resolve(SCRIPT), full, base, true)).orElse(List.of());
    }

    /**
     * 扫描单个目录，产出按优先级排序并按 格式:语言 去重的字幕候选。
     *
     * <p>排序键：rank（精确优先）→ 扩展名在 FORMATS 中的顺序 → 文件名；随后 putIfAbsent 按
     * format:language 去重，保留每种组合里排序最靠前的一个，避免同语言多份字幕重复展示。
     * 目录不存在或列举抛 IOException / UncheckedIOException 时返回空列表：外挂字幕是可选增强，
     * 目录被占用、无权限或正在写入都不应让音频播放失败，故静默降级而不上抛。
     *
     * @param directory 待扫描目录。
     * @param full 音频完整小写文件名，用于精确匹配。
     * @param base 音频去扩展名前缀，用于前缀匹配。
     * @param script true 表示在专辑 script 目录（只认 txt 且内容须为 VTT），false 表示普通字幕目录。
     * @return 去重后的字幕文件列表；目录不可读时为空列表。
     */
    private static List<CaptionFile> in(Path directory, String full, String base, boolean script) {
        // 目录非真实目录/符号链接/不可读则直接跳过，避免列出库外内容。
        if (!safeDirectory(directory)) return List.of();
        // Files.list 可能抛 IOException（目录被删、无权限）；统一在下方 catch 降级为空列表。
        try (var entries = Files.list(directory)) {
            var options = entries.map(path -> candidate(path, full, base, script)).flatMap(Optional::stream)
                    // 排序：rank 小者优先 → FORMATS 顺序（vtt>srt>ass>lrc）→ 文件名，决定多份候选的取舍。
                    .sorted(Comparator.comparingInt(CaptionFile::rank)
                            .thenComparingInt(file -> FORMATS.indexOf(file.track().format()))
                            .thenComparing(file -> file.track().name()))
                    .toList();
            // 按 格式:语言 分组去重；LinkedHashMap 保留首次（即优先级最高）命中。
            var selected = new LinkedHashMap<String, CaptionFile>();
            for (CaptionFile file : options) {
                // 键为 格式:语言；无语言标签时语言为空串，与带标签的版本视为不同轨道。
                String key = file.track().format() + ":" + file.track().language();
                // 同键只保留排序最靠前的一个文件。
                selected.putIfAbsent(key, file);
            }
            return List.copyOf(selected.values());
        } catch (IOException | java.io.UncheckedIOException exception) {
            // 静默降级：外挂字幕非必需，列举失败时返回空列表而非让音频请求报错。
            return List.of();
        }
    }

    /**
     * 判断单个文件是否为合法外挂字幕，并构造轨道元数据。
     *
     * <p>命名优先级在此落地：stem 等于音频完整名（如 song.wav.vtt 的 stem=song.wav）为 rank 0 精确匹配；
     * 仅等于/前缀匹配音频主干名（song.vtt、song.zh-CN.srt）为 rank 1。language 取主干名之后的后缀，
     * 须匹配 LANGUAGE 正则，非法后缀直接排除。还要通过 NOFOLLOW_LINKS 普通文件、toRealPath 自洽、
     * 非零且 ≤ CaptionParser.MAX_BYTES 的大小校验；script 模式另需内容能被 CaptionParser 识别为 VTT。
     * id 用路径的 UUID 派生，稳定且不含真实路径，便于前端/Android 引用而不泄露磁盘结构。
     *
     * @param path 候选文件路径。
     * @param full 音频完整小写文件名。
     * @param base 音频去扩展名前缀。
     * @param script 是否处于专辑 script 目录（此时只认 txt 文稿）。
     * @return 合法则返回 CaptionFile（含 rank），否则 Optional.empty()。
     */
    private static Optional<CaptionFile> candidate(Path path, String full, String base, boolean script) {
        String actualName = path.getFileName().toString();
        String lower = actualName.toLowerCase(Locale.ROOT);
        // 取最后一个点分隔扩展名：支持 song.wav.vtt 这类「音轨名 + 字幕扩展名」的双扩展名。
        int dot = lower.lastIndexOf('.');
        if (dot < 1) return Optional.empty();
        String ext = lower.substring(dot + 1);
        // script 目录只收 txt 文稿，普通目录只收 FORMATS 四种字幕扩展名。
        if (script ? !ext.equals("txt") : !FORMATS.contains(ext)) return Optional.empty();
        String stem = lower.substring(0, dot);
        // 精确匹配：stem 恰为音轨完整名（song.wav）或以其加点开头（song.wav.zh-CN）→ rank 0，优先级最高。
        boolean exact = stem.equals(full) || stem.startsWith(full + ".");
        // 精确匹配按完整音轨名比对，否则按去扩展名的主干名比对。
        String prefix = exact ? full : base;
        // 既不等于主干名、也不以主干名加点开头的文件与本音轨无关，排除。
        if (!stem.equals(prefix) && !stem.startsWith(prefix + ".")) return Optional.empty();
        // 主干名之后的部分即语言标签；stem 恰为主干名（song.vtt）时视为无语言标签。
        String language = stem.equals(prefix) ? "" : stem.substring(prefix.length() + 1);
        // 语言标签须匹配 LANGUAGE 正则，防止把 random/backup 之类后缀误当语言。
        if (!language.isEmpty() && !LANGUAGE.matcher(language).matches()) return Optional.empty();
        try {
            // 不跟随符号链接、toRealPath 自洽，双重防止软链接把字幕指向库外；再校验大小非零且不超 MAX_BYTES。
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())
                    || Files.size(path) == 0 || Files.size(path) > CaptionParser.MAX_BYTES) return Optional.empty();
            // script 文稿必须是 VTT 内容才当字幕，避免把普通说明 txt 误当歌词。
            if (script && !CaptionParser.isVtt(CaptionParser.readText(path))) return Optional.empty();
        } catch (IOException exception) {
            return Optional.empty();
        }
        // id 由路径 UTF-8 字节派生 UUID：同一路径稳定不变，且对外不暴露真实磁盘路径。
        String id = UUID.nameUUIDFromBytes(path.toString().getBytes(StandardCharsets.UTF_8)).toString();
        // 语言下划线统一成连字符（en_us→en-us）；script 文稿对外格式固定为 vtt。
        var track = new CaptionTrack(id, actualName, script ? "vtt" : ext, language.replace('_', '-'));
        // rank：精确匹配 0、前缀匹配 1，供 in 排序决定优先级。
        return Optional.of(new CaptionFile(track, path, exact ? 0 : 1));
    }

    /**
     * 判断目录是否可安全列举：必须是真实目录、不跟随符号链接，且 toRealPath 与自身一致。
     *
     * @param directory 待判定目录。
     * @return 安全可读返回 true；IO 异常一律返回 false（静默降级，不因字幕目录问题中断音频）。
     */
    static boolean safeDirectory(Path directory) {
        try {
            // NOFOLLOW_LINKS + toRealPath 自洽，双重防止符号链接把扫描引到媒体库之外。
            return Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) && directory.equals(directory.toRealPath());
        } catch (IOException exception) {
            return false;
        }
    }

    /** 对外暴露的字幕轨：稳定 id、原始文件名、格式（vtt/srt/ass/lrc）、语言标签（空串表示未标注）。 */
    record CaptionTrack(String id, String name, String format, String language) {
    }

    /** 内部候选：轨道元数据、真实文件路径与优先级 rank（0 精确 / 1 前缀）。 */
    record CaptionFile(CaptionTrack track, Path path, int rank) {
    }
}
