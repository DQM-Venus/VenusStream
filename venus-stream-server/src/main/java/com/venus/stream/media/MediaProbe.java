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

/**
 * 通过启动外部 ffprobe 进程探测媒体文件，把容器、视频、音频、字幕等原始信息解析成 MediaMetadata。
 * <p>在整体架构中，本类是「兼容播放」与媒体库扫描的元数据提供者：CompatiblePlayback 在创建
 * HLS 会话时，若索引中的元数据为空或探测版本（probeRevision）过旧，会调用本类的 read 现场重新探测；
 * 扫描入库时同样依赖它生成元数据。它协作的类包括：提供 ffprobe 路径、dataDir 与探测超时的
 * VenusProperties，判断扩展名与 MIME 的 LibraryFiles，承载结果的 MediaMetadata，以及解析
 * ffprobe JSON 的 Jackson ObjectMapper。
 * <p>关键设计取舍是「独立进程 + 临时 JSON 文件 + 超时强杀」：ffprobe 的 JSON 输出被重定向到 dataDir
 * 下的临时文件而非直接读管道，既能用 MAX_PROBE_BYTES 限制输出体积，也避免 stdout 管道缓冲写满后
 * 进程阻塞；进程受配置的探测超时（默认 30 秒）约束，超时或 finally 中仍存活时一律 destroyForcibly
 * 强杀并删除临时文件，防止僵死进程泄漏句柄、拖垮整个 Windows 服务端。之所以即便某些字段解析失败
 * 也尽量保留基础信息，是因为媒体库的目标是让文件尽量可入库、可播放，字段解析统一采用容错默认值
 * 与 null，而不是因个别字段异常导致整个探测失败。
 */
@Component
class MediaProbe {

    /** ffprobe JSON 输出的上限：4 MiB。超过即视为异常并放弃，避免损坏/异常文件产出超大 JSON 撑爆内存与磁盘。 */
    private static final long MAX_PROBE_BYTES = 4 * 1024 * 1024;

    /** 全局配置：提供 ffprobe 可执行文件、dataDir（临时 JSON 落盘目录）与探测超时（默认 30 秒）。 */
    private final VenusProperties properties;
    /** 线程安全的 Jackson 解析器，用于把 ffprobe 的 JSON 输出读成 JsonNode 树。 */
    private final ObjectMapper json;

    /**
     * 构造器注入配置与 JSON 解析器；本类为 Spring 单例组件、自身无可变状态，可被并发调用。
     *
     * @param properties 提供 ffprobe 路径、数据目录和探测超时的全局配置
     * @param json       用于解析 ffprobe JSON 的 ObjectMapper
     */
    MediaProbe(VenusProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    /**
     * 按文件扩展名推断 MIME 后探测媒体，是扫描入库等场景的便捷入口。
     *
     * @param file 媒体库内的文件路径
     * @return 解析得到的媒体元数据
     * @throws IOException          扩展名无法识别（MIME 为 null）、ffprobe 执行失败或输出异常时抛出
     * @throws InterruptedException 等待外部 ffprobe 进程时被中断时抛出
     */
    MediaMetadata read(Path file) throws IOException, InterruptedException {
        return read(file, LibraryFiles.mimeType(file));
    }

    /**
     * 探测指定文件并组装 MediaMetadata，是元数据生成的核心入口。
     *
     * @param file     媒体文件路径，将作为 ffprobe 的输入参数
     * @param mimeType 已判定的 MIME 类型；为 null 表示格式不受支持，直接失败；以 "audio/" 开头表示纯音频文件
     * @return 容器、视频/音频/字幕轨道及音频细节组成的元数据
     * @throws IOException          mimeType 为 null、ffprobe 失败或超时、JSON 体积超限或缺少可识别流时抛出
     * @throws InterruptedException 等待 ffprobe 进程时被中断时抛出
     */
    MediaMetadata read(Path file, String mimeType) throws IOException, InterruptedException {
        // 先挡掉未知扩展名：MIME 为 null 说明格式不受支持，无需启动外部进程。
        if (mimeType == null) throw new IOException("不支持此媒体格式。");
        // -show_format 取容器信息、-show_streams 取全部流；audio/ 前缀决定 describe 按纯音频还是视频校验。
        return describe(inspect(file, List.of("-show_format", "-show_streams")), mimeType.startsWith("audio/"));
    }

    /**
     * 定位不晚于 positionMs 的关键帧时间戳，供「保留原视频」（copy）转码从关键帧处精准起播。
     * <p>算法：把毫秒换成秒，用 -read_intervals 从该时间点读取紧随其后的 1 个视频包；若该包恰为关键帧
     * （flags 以 K 开头）且 pts 有效，则用 pts 减去容器 start_time 得到相对时间并返回；否则回退。
     * 之所以需要它，是因为 HLS 直接拷贝视频流（不重编码）时切点必须落在关键帧上，否则开头会花屏。
     *
     * @param file       媒体文件路径
     * @param positionMs 期望起播位置（毫秒），须 >= 0；为 0 时直接返回 0
     * @return 可用的关键帧相对起点（毫秒）；开头 12 秒内无法定位时回退为 0；更靠后无法定位时返回 null 表示放弃 copy
     * @throws IOException          ffprobe 失败、超时或 JSON 输出异常时抛出
     * @throws InterruptedException 等待 ffprobe 进程时被中断时抛出
     */
    Long keyframeBefore(Path file, long positionMs) throws IOException, InterruptedException {
        // 从头播放无需找关键帧，0 本身即为安全起点。
        if (positionMs == 0) return 0L;
        double position = positionMs / 1000.0;
        var result = packetAt(file, position);
        // 容器 start_time 常为非零（如带编辑列表的 MP4），换算成绝对时间需把它考虑进去。
        double start = result.path("format").path("start_time").asDouble(0);
        // start_time 明显非零时，按「相对位置 + start_time」重查，避免查到错误的时间点。
        if (Math.abs(start) >= .001) result = packetAt(file, position + start);
        // packets.path(0) 取区间内第一个包；path() 在缺失时返回 MissingNode，不会因空结果抛异常。
        var packet = result.path("packets").path(0);
        double pts = packet.path("pts_time").asDouble(Double.NaN);
        // 仅当首包是关键帧（flags 以 K 开头）且 pts 为有限数时，才把它作为可直接拷贝的起点。
        if (packet.path("flags").asString("").startsWith("K") && Double.isFinite(pts)) {
            // pts - start 还原为相对时间；Math.max(0,...) 防止负时间戳；仅接受不晚于请求位置的关键帧。
            long relative = Math.max(0, Math.round((pts - start) * 1000));
            if (relative <= positionMs) return relative;
        }
        // 开头 12 秒内即使没定位到关键帧也退回 0（片头通常已有关键帧）；更靠后则返回 null 让上层放弃 copy 降档。
        return positionMs <= 12_000 ? 0L : null;
    }

    /**
     * 读取指定秒数处的首个视频包（pts_time、flags）及容器起始时间，供 keyframeBefore 定位关键帧。
     *
     * @param file    媒体文件路径
     * @param seconds 查询时间点（秒）
     * @return 仅含 packet=pts_time,flags 与 format=start_time 的精简 JSON，减少输出体积
     * @throws IOException          ffprobe 失败、超时或输出异常时抛出
     * @throws InterruptedException 等待 ffprobe 进程时被中断时抛出
     */
    private JsonNode packetAt(Path file, double seconds) throws IOException, InterruptedException {
        // V:0 只选首个视频流；"%+#1" 表示从 seconds 起读 1 个包；Locale.ROOT 保证小数点为 '.' 不受系统语言影响。
        return inspect(file, List.of("-select_streams", "V:0", "-read_intervals",
                String.format(Locale.ROOT, "%.6f%%+#1", seconds), "-show_entries", "packet=pts_time,flags:format=start_time"));
    }

    /**
     * 以「独立进程 + 临时 JSON 文件」模板执行一次 ffprobe，返回解析后的 JsonNode 树。
     * <p>模板统一处理三类约束：输出体积（MAX_PROBE_BYTES 上限）、进程超时（默认 30 秒）与资源回收
     * （finally 中强杀存活进程并删除临时文件）。30 秒的取舍在于：本地高清文件探测通常秒级完成，
     * 但网络盘或受损大文件可能拖很久，宁可超时放弃这一次探测，也不能让 ffprobe 无限占用进程与句柄。
     *
     * @param file    输入媒体文件路径，置于命令末尾
     * @param options 附加的 ffprobe 参数（如 -show_format / -show_entries / -read_intervals）
     * @return ffprobe JSON 输出解析成的 JsonNode
     * @throws IOException          临时文件创建失败、进程超时、非零退出、输出超限或读取失败时抛出
     * @throws InterruptedException 等待进程期间被中断时抛出
     */
    private JsonNode inspect(Path file, List<String> options) throws IOException, InterruptedException {
        // 临时 JSON 落在 dataDir，保证与媒体库同盘且可写；文件名 probe-*.json，用完即删。
        Path output = Files.createTempFile(properties.dataDir().toAbsolutePath(), "probe-", ".json");
        // process 提到 try 外，便于 finally 统一回收；初始 null 覆盖 start() 前就抛异常的情况。
        Process process = null;
        try {
            // -v error 只报错、-protocol_whitelist file 禁止 ffprobe 访问网络或管道协议，缩小外部输入面。
            var args = new ArrayList<>(List.of(properties.ffprobe(), "-v", "error", "-protocol_whitelist", "file"));
            args.addAll(options);
            args.addAll(List.of("-of", "json", file.toString()));
            // 用重定向把 JSON 写入临时文件：避免直接读 stdout 管道，管道缓冲写满会阻塞子进程造成假死。
            process = new ProcessBuilder(args)
                    .redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            // 主动关闭子进程 stdin，避免 ffprobe 等待输入而挂起。
            process.getOutputStream().close();
            // 以配置的超时（默认 30 秒）等待；超时即抛异常，绝不无限期等待外部进程。
            if (!process.waitFor(properties.probeTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                throw new IOException("媒体探测超时。");
            }
            // 非零退出或 JSON 体积超过 4 MiB 都视为不可用，防止把残缺或异常输出当成有效元数据。
            if (process.exitValue() != 0 || Files.size(output) > MAX_PROBE_BYTES) {
                throw new IOException("无法读取媒体参数。");
            }
            // 从临时文件流式读取并解析；try-with-resources 保证输入流关闭。
            try (var input = Files.newInputStream(output)) {
                return json.readTree(input);
            }
        } finally {
            // 无论成功、失败还是超时，只要进程仍存活就强制销毁，杜绝僵死 ffprobe 泄漏句柄。
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                try {
                    // 给强杀留 2 秒收敛窗口；被中断则恢复中断标志，不吞掉中断状态。
                    process.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            // 删除临时 JSON；deleteIfExists 兼容进程从未创建输出文件的情形，不因文件缺失报错。
            Files.deleteIfExists(output);
        }
    }

    /**
     * 把 ffprobe 的 format/streams JSON 归一化为 MediaMetadata，是所有字段解析与容错的核心。
     * <p>全程用 path() 取值：字段缺失时得到 MissingNode 而非抛异常，再配合各 positiveX/text 辅助方法
     * 把无效值转成 null。这正是「探测失败仍要保留基础信息」的落点——个别字段读不到不会让整个文件
     * 探测失败，能推断的尽量推断（如用 size 与 duration 估算码率），缺失项以 null 表示。
     *
     * @param root      ffprobe 输出的根 JsonNode
     * @param audioFile 是否为纯音频文件，决定校验音频流还是视频流，以及是否构造 AudioDetails
     * @return 组装完成的元数据（含 PROBE_REVISION 版本号）
     * @throws IOException 纯音频无音频流、或视频文件无视频流时抛出，视为不可识别的媒体
     */
    private static MediaMetadata describe(JsonNode root, boolean audioFile) throws IOException {
        JsonNode format = root.path("format");
        // 只取第一个「真正」的视频流：attached_pic（封面或内嵌图片）单独记录，不当作可播放视频。
        JsonNode video = null;
        // 第一条音频流，用于纯音频文件构造 AudioDetails。
        JsonNode firstAudio = null;
        // 记录封面图所在的流索引，供上层提取封面。
        Integer coverStreamIndex = null;
        List<MediaMetadata.Track> audio = new ArrayList<>();
        List<MediaMetadata.Track> subtitles = new ArrayList<>();
        // 遍历所有流按 codec_type 分类；未知类型（如 data 或 attachment）走 default 忽略。
        for (JsonNode stream : root.path("streams")) {
            switch (stream.path("codec_type").asString("")) {
                case "video" -> {
                    // disposition.attached_pic=1 表示这是内嵌封面图，记录其 index 而非当作视频流。
                    if (stream.path("disposition").path("attached_pic").asInt(0) == 1) {
                        int index = stream.path("index").asInt(-1);
                        if (coverStreamIndex == null && index >= 0) coverStreamIndex = index;
                    } else if (video == null) {
                        // 只保留第一个非封面视频流，多视频轨时以首个为准。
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
        // 关键校验：纯音频必须有音频流、视频文件必须有视频流，否则整个探测判为失败。
        if ((audioFile && firstAudio == null) || (!audioFile && video == null)) {
            throw new IOException(audioFile ? "文件中没有可识别的音频流。" : "文件中没有可识别的视频流。");
        }
        // 纯音频文件没有视频流，用 MissingNode 占位，使后续 text()/positiveX() 统一返回 null 而无需分支判空。
        if (video == null) video = MissingNode.getInstance();
        // 帧率优先取 avg_frame_rate（平均帧率，更贴近真实播放），取不到再回退 r_frame_rate。
        Double rate = frameRate(text(video, "avg_frame_rate"));
        if (rate == null) {
            rate = frameRate(text(video, "r_frame_rate"));
        }
        // 码率、时长、体积一律走容错解析：缺失或非正数都返回 null，不阻断整体。
        Long bitrate = positiveLong(format.path("bit_rate"));
        Double duration = positiveNumber(format.path("duration").asString(""));
        Long size = positiveLong(format.path("size"));
        // 容器未给出 bit_rate 时，用「体积乘 8 除以时长」估算，尽量补全基础信息。
        if (bitrate == null && size != null && duration != null) {
            bitrate = Math.round(size * 8.0 / duration);
        }
        // 仅纯音频文件构造 AudioDetails（采样率、位深、声道、封面流）；视频文件该字段为 null。
        MediaMetadata.AudioDetails audioDetails = audioFile
                ? new MediaMetadata.AudioDetails(text(firstAudio, "codec_name"), parsedInteger(firstAudio, "sample_rate"),
                        audioBitDepth(firstAudio), positiveInteger(firstAudio.path("channels")), coverStreamIndex)
                : null;
        // 组装最终元数据；List.copyOf 生成不可变副本；末尾写入 PROBE_REVISION 供缓存失效判断。
        return new MediaMetadata(text(format, "format_name"), duration, text(video, "codec_name"),
                text(video, "profile"), text(video, "pix_fmt"), positiveInteger(video.path("width")),
                positiveInteger(video.path("height")), rate, bitrate, List.copyOf(audio), List.copyOf(subtitles),
                audioDetails, audioFile ? null : coverStreamIndex, text(video, "color_transfer"), MediaMetadata.PROBE_REVISION);
    }

    /**
     * 读取音频位深，优先用 bits_per_raw_sample（原始采样位深），缺失时回退 bits_per_sample。
     *
     * @param stream 单个流的 JsonNode
     * @return 位深（bit）；两个字段都不可用时返回 null
     */
    private static Integer audioBitDepth(JsonNode stream) {
        Integer raw = parsedInteger(stream, "bits_per_raw_sample");
        return raw != null ? raw : parsedInteger(stream, "bits_per_sample");
    }

    /**
     * 把字段解析为正整数，非数字或非正数统一返回 null（容错，不抛异常）。
     *
     * @param stream 单个流的 JsonNode
     * @param field  待解析的字段名
     * @return 大于 0 的整数值；无效时返回 null
     */
    private static Integer parsedInteger(JsonNode stream, String field) {
        try {
            int value = Integer.parseInt(stream.path(field).asString(""));
            return value > 0 ? value : null;
        } catch (NumberFormatException exception) {
            // 字段缺失、为 "N/A" 或非数字都走这里，视为未知而非失败。
            return null;
        }
    }

    /**
     * 把一条音频或字幕流转换为 MediaMetadata.Track。
     *
     * @param stream 单个流的 JsonNode
     * @return 含编解码、语言、标题、声道、流索引及是否默认轨的轨道信息
     */
    private static MediaMetadata.Track track(JsonNode stream) {
        JsonNode tags = stream.path("tags");
        int index = stream.path("index").asInt(-1);
        // language/title 常缺失，用 text() 归一为 null；index 为 -1（无效）时转成 null；default 标记决定是否默认轨。
        return new MediaMetadata.Track(text(stream, "codec_name"), text(tags, "language"), text(tags, "title"),
                positiveInteger(stream.path("channels")), index < 0 ? null : index,
                stream.path("disposition").path("default").asInt(0) == 1);
    }

    /**
     * 读取字符串字段并归一化：空白串或 ffprobe 的占位值 "N/A" 视为缺失，返回 null。
     *
     * @param node  待取值的 JsonNode（用 path() 保证缺失时为 MissingNode）
     * @param field 字段名
     * @return 有效字符串；缺失、空白或 N/A 时返回 null
     */
    private static String text(JsonNode node, String field) {
        String value = node.path(field).asString("");
        // 统一把「空」收敛成 null，上游据此判断字段是否可用，避免把占位符当真实值。
        return value.isBlank() || value.equals("N/A") ? null : value;
    }

    /**
     * 解析帧率字符串，兼容分数（如 30000/1001）与小数（如 29.97）两种 ffprobe 表达。
     *
     * @param value 帧率字符串；为 null 直接返回 null
     * @return 有限且大于 0 的帧率；格式非法、分母为 0 或结果非有限时返回 null
     */
    private static Double frameRate(String value) {
        if (value == null) {
            return null;
        }
        int separator = value.indexOf('/');
        // 无斜杠：按普通小数解析。
        if (separator < 0) {
            return positiveNumber(value);
        }
        // 有斜杠：分别解析分子分母，任一侧无效则整体判空。
        Double numerator = positiveNumber(value.substring(0, separator));
        Double denominator = positiveNumber(value.substring(separator + 1));
        if (numerator == null || denominator == null) {
            return null;
        }
        double rate = numerator / denominator;
        // 排除除零或溢出造成的 NaN、Infinity，只接受有限正数。
        return Double.isFinite(rate) && rate > 0 ? rate : null;
    }

    /**
     * 把字符串解析为有限正数（double），非数字、无穷或非正数返回 null。
     *
     * @param value 待解析字符串
     * @return 有限正数；否则 null
     */
    private static Double positiveNumber(String value) {
        try {
            double parsed = Double.parseDouble(value);
            return Double.isFinite(parsed) && parsed > 0 ? parsed : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * 把 JsonNode 读作 long，仅正值有效；缺失或非数字由 asLong(0) 归一为 0 再判空。
     *
     * @param node 待取值的 JsonNode
     * @return 正数 long；否则 null
     */
    private static Long positiveLong(JsonNode node) {
        long value = node.asLong(0);
        return value > 0 ? value : null;
    }

    /**
     * 把 JsonNode 读作 int，仅正值有效；缺失或非数字由 asInt(0) 归一为 0 再判空。
     *
     * @param node 待取值的 JsonNode
     * @return 正数 int；否则 null
     */
    private static Integer positiveInteger(JsonNode node) {
        int value = node.asInt(0);
        return value > 0 ? value : null;
    }
}
