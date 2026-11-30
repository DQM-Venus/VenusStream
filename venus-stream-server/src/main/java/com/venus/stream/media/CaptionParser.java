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

/**
 * 字幕文本解析工具：把 VTT / SRT / ASS / LRC 四种格式统一解析成按开始时间升序排列的 {@link Cue} 列表。
 *
 * <p>架构位置：无状态的静态工具类，位于 media 包底层，被 {@link VideoSubtitles}（解析 FFmpeg 转出的 WebVTT
 * 窗口）、{@link AudioSidecars}（校验外挂脚本是否为 VTT）、{@link AudioController}（解析音轨外挂字幕）复用；
 * 自身不访问数据库、不持有 Spring 状态，只做「字节 → 文本 → Cue」的纯转换。
 *
 * <p>关键取舍：先由 {@code readText} 做编码探测（UTF-8 优先、失败回退 GB18030，并识别 UTF-16 BOM），再按
 * 格式分派到各自状态机；四种格式最终都归一成 startMs/endMs/text 三元组，使前端网页与 Android 端拿到
 * 一致的数据结构。之所以「损坏即拒绝而非降级」：字幕时间轴错位或半截解析会产出错误字幕，比明确报错更
 * 误导用户，故 parse 对空结果或超量结果一律抛 IOException 而不是返回部分数据。
 *
 * <p>约束：单文件字节上限 MAX_BYTES（2 MiB）、单文件 cue 条数上限 MAX_CUES（2 万条），防止超大或恶意
 * 字幕撑爆内存；时间戳统一按毫秒换算，排序与去重在 parse/add 中收口。
 */
final class CaptionParser {

    /** 单个字幕文件允许读取的最大字节数（2 MiB）；同时被 VideoSubtitles 用作 FFmpeg 输出上限、AudioSidecars 用作外挂字幕大小上限。 */
    static final int MAX_BYTES = 2 * 1024 * 1024;
    /** 单个字幕文件允许解析出的最大 cue 条数（2 万）；超过即拒绝，防止超长字幕撑大内存与响应体。 */
    private static final int MAX_CUES = 20_000;
    /** 匹配一条时间轴行：起止时间戳之间以 --> 分隔，行尾允许附加 WebVTT 的 cue 设置；两侧空白被忽略。 */
    private static final Pattern TIMING = Pattern.compile("^\\s*(\\S+)\\s+-->\\s+(\\S+)(?:\\s.*)?$");
    /** 匹配时间戳：可选小时、分钟、秒与 1-3 位小数，分隔符为 . 或 ,；用于四种格式起止时间到毫秒的换算。 */
    private static final Pattern CLOCK = Pattern.compile("(?:(\\d{1,5}):)?(\\d{1,5}):([0-5]\\d)[.,](\\d{1,3})");
    /** 匹配 LRC 行首的 [分:秒(.毫秒)] 时间戳标签，捕获组内为时间文本；一行可连续出现多个。 */
    private static final Pattern LRC_TIME = Pattern.compile("\\[(\\d{1,5}:[0-5]\\d(?:[.:]\\d{1,3})?)\\]");
    /** 匹配整行 [offset:±毫秒] 全局偏移标签；MULTILINE 使 ^/$ 作用于每行，并忽略大小写。 */
    private static final Pattern LRC_OFFSET = Pattern.compile("^\\s*\\[offset:\\s*([+-]?\\d{1,9})\\s*\\]\\s*$",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
    /** 匹配 LRC 增强格式的逐字时间标签 <分:秒>，解析正文时统一剔除。 */
    private static final Pattern WORD_TIME = Pattern.compile("<\\d{1,5}:[0-5]\\d(?:[.:]\\d{1,3})?>");
    /** 匹配 ASS 覆写代码里的绘图指令（以 \p 后接 1-9 开头），此类对白不是纯文本字幕，直接跳过。 */
    private static final Pattern ASS_DRAWING = Pattern.compile("\\{[^}]*\\\\p[1-9]");

    /** 工具类不允许实例化，私有构造器仅用于阻断默认构造。 */
    private CaptionParser() {
    }

    /**
     * 读取字幕文件字节并解码为文本，完成编码探测与 BOM 处理。
     *
     * <p>最多读取 MAX_BYTES+1 字节：先按 UTF-16LE/BE 的 BOM 判定，再尝试严格 UTF-8 解码（失败即视为
     * GB18030 中文编码），并去掉 UTF-8 BOM。用严格解码而非「替换乱码字符」，是为了让编码不匹配在解码
     * 阶段就抛异常、由 GB18030 正确还原中文，而不是静默产出一片替换符。
     *
     * @param path 字幕文件路径，由 VideoSubtitles / AudioSidecars / AudioController 等调用方提供。
     * @return 解码后的字幕全文；UTF-16 分支跳过 2 字节 BOM，UTF-8 分支去掉开头 U+FEFF。
     * @throws IOException 文件不可读或超过 MAX_BYTES 字节时抛出；GB18030 解码失败亦向外传播。
     */
    static String readText(Path path) throws IOException {
        byte[] bytes;
        try (var input = Files.newInputStream(path)) {
            // 只读 MAX_BYTES+1 字节：多读 1 字节用于判定是否超限，避免把整个大文件读进内存。
            bytes = input.readNBytes(MAX_BYTES + 1);
        }
        // 超限即拒绝：字幕全量解析会把整段文本与 cue 列表常驻内存，必须先卡住大小上限。
        if (bytes.length > MAX_BYTES) throw new IOException("字幕文件超过大小限制。");
        // 用同一 ByteBuffer 供多次解码尝试复用；rewind 可在 UTF-8 失败后从字节起点按 GB18030 重解码。
        var body = ByteBuffer.wrap(bytes);
        // BOM 探测：仅当前两字节为 FF FE / FE FF 时按 UTF-16LE/BE 解码，position(2) 跳过 BOM。
        if (bytes.length >= 2) {
            int prefix = body.getShort(0) & 0xffff;
            // 小端 BOM（FF FE）→ UTF-16LE；大端 BOM（FE FF）→ UTF-16BE，二者互斥且优先于 UTF-8 判定。
            if (prefix == 0xfffe) return StandardCharsets.UTF_16LE.newDecoder().decode(body.position(2)).toString();
            if (prefix == 0xfeff) return StandardCharsets.UTF_16BE.newDecoder().decode(body.position(2)).toString();
        }
        // 无 UTF-16 BOM：先按严格 UTF-8 解码，解码器遇到非法字节会抛 CharacterCodingException。
        try {
            // 去掉 UTF-8 文本开头的 U+FEFF（BOM），避免它混进首条字幕正文或破坏 WEBVTT 头部识别。
            return StandardCharsets.UTF_8.newDecoder().decode(body).toString().replaceFirst("^\\uFEFF", "");
        } catch (CharacterCodingException exception) {
            // 非 UTF-8 即按 GB18030 重解码：覆盖 GBK/GB18030 简体中文及繁体字幕，rewind 回到字节起点。
            return Charset.forName("GB18030").newDecoder().decode(body.rewind()).toString();
        }
    }

    /**
     * 判断文本是否为 WebVTT：首行须以 WEBVTT 开头，其后为空白字符加任意内容或直接结束。
     *
     * <p>(?s) 让点号跨行匹配；字符类里用 \\t\\r\\n 让正则引擎解释转义，限定头部后允许出现的空白，
     * 防止把普通文本误判成 VTT。
     *
     * @param text 待判定的字幕全文。
     * @return 命中 WEBVTT 头部返回 true；SRT/ASS/LRC 或普通文本返回 false。
     */
    static boolean isVtt(String text) {
        return text.matches("(?s)^WEBVTT(?:[ \\t\\r\\n].*|$)");
    }

    /**
     * 解析 FFmpeg 抽取出的 WebVTT 窗口文本；空窗口（仅 WEBVTT 头）直接返回空列表。
     *
     * <p>VideoSubtitles 按 60 秒分窗调用 FFmpeg，某窗口可能确实没有任何字幕，此时 FFmpeg 仍输出只有头部
     * 的 WebVTT；这里短路成空列表，避免把「本窗口无字幕」误判成损坏文件而抛异常。
     *
     * @param text 单个时间窗口的 WebVTT 文本。
     * @return 该窗口的 cue 列表；无字幕时为不可变空列表。
     * @throws IOException 非空文本但解析失败或 cue 越界时由 parse 抛出。
     */
    static List<Cue> parseVideoWindow(String text) throws IOException {
        if ("WEBVTT".equals(text.strip())) return List.of();
        return parse(text, "vtt");
    }

    /**
     * 按格式把字幕全文解析成统一的 Cue 列表，是四种格式解析的总入口。
     *
     * <p>先把 CRLF/CR 统一成 LF 再分派：vtt 需先通过 isVtt 头部校验，srt/ass/lrc 各有独立状态机，未知
     * 格式返回空列表。解析结果为空或超过 MAX_CUES 一律抛 IOException——损坏字幕「拒绝而非降级」，避免
     * 把错位、半截或伪造的时间轴当成正确字幕返回；最后按 startMs 升序排序，保证跨端时间轴一致。
     *
     * @param text 已由 readText 解码并处理 BOM 后的字幕全文。
     * @param format 格式标识，取值 "vtt"/"srt"/"ass"/"lrc"；其它值不解析并以空结果触发拒绝。
     * @return 按开始时间升序排列的不可变 cue 列表。
     * @throws IOException 找不到有效字幕或 cue 条数超过 MAX_CUES 时抛出，由上层转成 422。
     */
    static List<Cue> parse(String text, String format) throws IOException {
        // 统一换行符：四种状态机都按 LF 切分，先把 CRLF/CR 归一，避免 Windows 字幕解析出空块或错位。
        String lines = text.replace("\r\n", "\n").replace('\r', '\n');
        // 格式分派：VTT 头部不符直接给空结果（随后被判为损坏），SRT/ASS/LRC 分别走各自状态机。
        List<Cue> cues = switch (format) {
            case "vtt" -> isVtt(lines) ? timed(lines, true) : List.of();
            case "srt" -> timed(lines, false);
            case "ass" -> ass(lines);
            case "lrc" -> lrc(lines);
            default -> List.of();
        };
        // 拒绝而非降级：空结果或超量结果都视为损坏/恶意字幕，抛异常让上层报错，绝不返回部分数据。
        if (cues.isEmpty() || cues.size() > MAX_CUES) throw new IOException("找不到有效字幕，或字幕条数超出限制。");
        // 统一按开始时间升序排序：各格式原始顺序未必有序（尤其 LRC 多时间戳），保证前端/Android 时间轴一致。
        return cues.stream().sorted(Comparator.comparingLong(Cue::startMs)).toList();
    }

    /**
     * 解析 VTT / SRT 的「块」结构：以空行切分 cue 块，逐块找出时间轴行与正文。
     *
     * <p>状态机流程：vtt 从下标 1 起跳过 WEBVTT 头；跳过 NOTE/STYLE/REGION 元数据块；时间轴行可能在
     * 首行（无序号）或第二行（SRT 有序号）；用 TIMING 校验后把其余行拼成正文，再交给 clean 去标签、
     * clock 换算毫秒。任一环节不合法就跳过该块，不抛异常。
     *
     * @param text 已归一换行的字幕全文。
     * @param vtt true 表示 WebVTT（需跳过头部、跳过元数据块、下标从 1 起），false 表示 SRT。
     * @return 解析到的 cue 列表；尚未排序，由 parse 统一按开始时间收口。
     */
    private static List<Cue> timed(String text, boolean vtt) {
        var cues = new ArrayList<Cue>();
        // 以「换行 + 可选空白 + 换行」切分 cue 块：兼容块间含空格或制表符的空行。
        String[] blocks = text.split("\\n[ \\t]*\\n");
        // VTT 下标从 1 起跳过 WEBVTT 头；SRT 从 0 起，逐块解析。
        for (int i = vtt ? 1 : 0; i < blocks.length; i++) {
            String block = blocks[i];
            String[] lines = block.split("\n");
            // 少于两行不足以构成「时间轴 + 正文」；VTT 的 NOTE/STYLE/REGION 元数据块直接跳过。
            if (lines.length < 2 || (vtt && lines[0].matches("NOTE(?:[ \\t].*)?|STYLE|REGION"))) continue;
            // 时间轴行位置：首行含 --> 则无序号（常见 VTT），否则序号占首行、时间轴在第二行（SRT）。
            int index = lines[0].contains("-->") ? 0 : 1;
            if (index + 1 >= lines.length) continue;
            var timing = TIMING.matcher(lines[index]);
            // TIMING 校验起止时间戳格式；不匹配即视为损坏块跳过，不产出半截 cue。
            if (!timing.matches()) continue;
            // 时间轴行之后的所有行拼成多行正文，保留字幕内原有的换行。
            String body = String.join("\n", java.util.Arrays.copyOfRange(lines, index + 1, lines.length));
            // 起止时间换算毫秒、正文去标签，再由 add 统一过滤无效条目。
            add(cues, clock(timing.group(1)), clock(timing.group(2)), clean(body));
        }
        return cues;
    }

    /**
     * 解析 ASS/SSA：只在 [Events] 段内处理 Dialogue 行，按 Format 列定位起止时间与正文。
     *
     * <p>状态机：遇段头 [xxx] 切换 events 标志；Format: 行动态覆盖列名（默认 layer/start/end/style/name/
     * marginl/marginr/marginv/effect/text）；Dialogue: 行按列数切分并取 start/end/text 三列。含绘图指令的
     * 矢量对白无法当纯文本，直接跳过；其余去掉覆写代码，并把 \N、\n 转成换行、\h 转成空格，保留 ASS
     * 的强制换行语义。
     *
     * @param text 已归一换行的 ASS/SSA 全文。
     * @return 解析到的 cue 列表；列数不符、缺列或纯绘图的对白行被跳过。
     */
    private static List<Cue> ass(String text) {
        var cues = new ArrayList<Cue>();
        // 段状态：仅处于 [Events] 段内时才解析 Dialogue，脚本信息/样式等其它段跳过。
        boolean events = false;
        // 默认 Format 列顺序；脚本自带 Format: 行会覆盖它，以适配列顺序不同的 ASS。
        List<String> columns = List.of("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv",
                "effect", "text");
        // 逐行扫描：先判定段头，再按 events 状态决定是否处理当前行。
        for (String line : text.split("\n")) {
            String lower = line.stripLeading().toLowerCase(Locale.ROOT);
            // 段头切换：只有 [events]（忽略大小写）才置位，离开该段即停止解析对白。
            if (lower.startsWith("[")) events = lower.strip().equals("[events]");
            if (!events) continue;
            if (lower.startsWith("format:")) {
                // Format: 行按逗号拆出列名，后续按名定位 start/end/text，兼容乱序列。
                columns = java.util.Arrays.stream(lower.substring(7).split(",")).map(String::strip).toList();
            } else if (lower.startsWith("dialogue:")) {
                // Dialogue: 行去掉 9 字符前缀后按列数切分；列数不符或三列缺失即视为损坏行跳过。
                int start = columns.indexOf("start");
                int end = columns.indexOf("end");
                int body = columns.indexOf("text");
                String[] values = line.stripLeading().substring(9).split(",", columns.size());
                if (values.length != columns.size() || start < 0 || end < 0 || body < 0) continue;
                String dialogue = values[body];
                // 含绘图指令的对白是矢量图形而非文字，无法安全转文本，直接丢弃。
                if (ASS_DRAWING.matcher(dialogue).find()) continue;
                // 去掉 {...} 覆写代码，并把 ASS 的 \N/\n 换行、\h 空格还原成普通字符，保留强制换行语义。
                dialogue = dialogue.replaceAll("\\{[^}]*}", "").replace("\\N", "\n").replace("\\n", "\n")
                        .replace("\\h", " ");
                // 起止时间换算毫秒后交给 add 校验并产出统一 cue。
                add(cues, clock(values[start].strip()), clock(values[end].strip()), dialogue.strip());
            }
        }
        return cues;
    }

    /**
     * 解析 LRC 歌词：支持一行多个时间戳、全局 [offset:] 偏移与逐字时间标签。
     *
     * <p>状态机：先读 [offset:±毫秒]（正偏移使字幕提前）；逐行用 LRC_TIME 找出行首连续的时间标签，
     * 换算毫秒并减去 offset，同一时刻的多段文本用 TreeMap 归并以换行拼接；相邻时间点两两成 cue，
     * 末时间点产出 endMs 为 null 的开放式 cue。
     *
     * @param text 已归一换行的 LRC 全文。
     * @return 按时间升序的 cue 列表；最后一条没有结束时间。
     */
    private static List<Cue> lrc(String text) {
        // 提取全局 [offset:] 偏移（毫秒）；find 可在全文任意一行命中该标签。
        var offsetTag = LRC_OFFSET.matcher(text);
        // LRC 的正偏移使字幕提前出现。
        long offset = offsetTag.find() ? Long.parseLong(offsetTag.group(1)) : 0;
        // TreeMap 以毫秒为键：同一时间戳的多行文本归并到一起，遍历时天然按时间升序。
        var byTime = new TreeMap<Long, List<String>>();
        // 逐行处理：每行可能携带多个连续时间戳，对应同一句歌词出现在多个时刻。
        for (String line : text.split("\n")) {
            String trimmed = line.stripLeading();
            var matcher = LRC_TIME.matcher(trimmed);
            // 收集本行所有时间标签换算出的起点毫秒。
            var positions = new ArrayList<Long>();
            int next = 0;
            // 只接受紧接前一标签之后的连续时间标签，忽略夹在歌词中间的杂散标签。
            while (matcher.find(next) && matcher.start() == next) {
                String stamp = matcher.group(1);
                int colon = stamp.lastIndexOf(':');
                // 兼容 [时:分:秒] 三段式：把最后一个冒号改成点，统一成 clock 可解析的 分:秒.毫秒。
                if (stamp.indexOf(':') != colon) stamp = stamp.substring(0, colon) + "." + stamp.substring(colon + 1);
                // 换算毫秒；无小数部分补 ".0"，非法格式返回 -1 会被过滤。
                long start = clock(stamp.contains(".") ? stamp : stamp + ".0");
                // 减去全局偏移（正 offset 使字幕提前），并用 max(0,..) 防止出现负时间。
                if (start >= 0) positions.add(Math.max(0, start - offset));
                next = matcher.end();
                // 跳过标签之间的空白，使下一个标签仍从 next 处「紧接着」被匹配。
                while (next < trimmed.length() && Character.isWhitespace(trimmed.charAt(next))) next++;
            }
            // 去掉逐字时间标签 <分:秒>，余下部分即本行歌词正文。
            String body = WORD_TIME.matcher(trimmed.substring(next)).replaceAll("").strip();
            // 把同一行歌词挂到它所有的起点时间上（一行多时间戳 → 同一文本对应多份）。
            for (Long position : positions) {
                byTime.computeIfAbsent(position, ignored -> new ArrayList<>()).add(body);
            }
        }
        var cues = new ArrayList<Cue>();
        // 相邻时间点两两成 cue：previous 作起点、当前时间作终点。
        Long previous = null;
        // 遍历升序时间点，前一段的结束时间即下一段的开始时间。
        for (var entry : byTime.entrySet()) {
            // 正文为该时间点归并出的全部文本；add 负责过滤空白与非法时间。
            if (previous != null) add(cues, previous, entry.getKey(), String.join("\n", byTime.get(previous)).strip());
            previous = entry.getKey();
        }
        // 末时间点没有后续时间，产出 endMs 为 null 的开放式 cue（持续到歌曲结束）。
        if (previous != null) {
            String last = String.join("\n", byTime.get(previous)).strip();
            // 仅当末段文本非空才追加，避免尾部产生空白 cue。
            if (!last.isEmpty()) cues.add(new Cue(previous, null, last));
        }
        return cues;
    }

    /**
     * 把 CLOCK 正则匹配到的时间文本换算成毫秒。
     *
     * <p>支持 [时:]分:秒.毫秒 或逗号分隔；小数补足两位后取前三位当毫秒。三段式且分钟 > 59 视为
     * 畸形时间戳返回 -1，避免把它算成有效 cue。
     *
     * @param value 单个时间戳文本。
     * @return 毫秒值；格式不匹配或分钟越界时返回 -1，由 add 过滤。
     */
    private static long clock(String value) {
        var time = CLOCK.matcher(value);
        // 不匹配 CLOCK 即返回 -1（哨兵值），由 add 统一丢弃该 cue。
        if (!time.matches()) return -1;
        long hour = time.group(1) == null ? 0 : Long.parseLong(time.group(1));
        long minute = Long.parseLong(time.group(2));
        // 带小时的三段式要求分钟 ≤ 59，否则视为非法时间戳。
        if (time.group(1) != null && minute > 59) return -1;
        // 小数位补两位再取前三位，兼顾 1 位（十分秒）、2 位与 3 位毫秒写法。
        String fraction = time.group(4) + "00";
        // 累加时/分/秒为总秒数 ×1000，再加上毫秒部分。
        return ((hour * 60 + minute) * 60 + Long.parseLong(time.group(3))) * 1000
                + Integer.parseInt(fraction.substring(0, 3));
    }

    /**
     * 清洗字幕正文：去掉 HTML 标签与 WebVTT 内联时间标签，还原常见 HTML 实体并去首尾空白。
     *
     * @param text 原始正文，可能含多行。
     * @return 清洗后的纯文本。
     */
    private static String clean(String text) {
        // 去掉 <b>/<i> 等 HTML 标签及 <00:00:01.000> 内联时间标签，只保留可见文字。
        return text.replaceAll("</?[A-Za-z][^>\\n]*>|<\\d[^>\\n]*>", "")
                // 还原常见 HTML 实体；&amp; 放最后，避免把已还原的 & 再次转义。
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&").strip();
    }

    /**
     * 统一收口 cue 产出：仅接受起点非负、终点晚于起点且正文非空的条目，过滤无效或半截字幕。
     *
     * @param cues 结果列表，被调用方传入并原地追加。
     * @param start 起点毫秒；clock 返回 -1 表示时间非法。
     * @param end 终点毫秒，必须大于 start。
     * @param text 已清洗的正文，空白文本会被跳过。
     */
    private static void add(List<Cue> cues, long start, long end, String text) {
        // 时间合法、区间为正、正文非空才产出 cue，损坏块在此被静默过滤。
        if (start >= 0 && end > start && !text.isBlank()) cues.add(new Cue(start, end, text));
    }

    /** 统一字幕条目：起点毫秒、终点毫秒（末条 LRC 可为 null）、清洗后的纯文本正文。 */
    record Cue(long startMs, Long endMs, String text) {
    }
}
