package com.venus.stream.media;

import java.util.List;

/**
 * 单个媒体文件经 ffprobe 探测后得到的技术元数据，是可序列化进 media.metadata_json 的只读快照。
 *
 * <p>架构位置：由 MediaProbe.describe 依据 ffprobe 的 JSON 输出构造，经 MediaIndex.save 以 Jackson 序列化写入
 * media.metadata_json；读取时由 MediaIndex.readItem 反序列化回填到 MediaItem.metadata，CompatiblePlayback、
 * VideoSubtitles 等据此决定播放方式与轨道选择。
 *
 * <p>设计取舍：除 probeRevision 外所有组件都用包装类型或对象，是因为 ffprobe 对缺失/「N/A」字段没有统一表示，
 * 统一以 null 表达「未知/不适用」，让调用方显式判空而不是误用 0 或空串；轨道列表用 List.copyOf 固化为不可变列表，
 * 空列表表示「无此类轨道」而非 null。probeRevision 用原始 int，保证每个实例都带有版本标记。
 *
 * <p>约束：本对象只在扫描/探测阶段生成，一旦写入数据库即视为缓存，不随播放过程变化；容器、编码等字符串
 * 由 MediaProbe.text 归一化，空白或「N/A」会转成 null，故比较时应判空而非假设非空。
 *
 * @param container 容器格式名称（format.format_name，可含逗号分隔的多个名称）；缺失时为 null。
 * @param durationSeconds 时长，单位秒（Double）；解析失败或缺失时为 null。
 * @param videoCodec 视频流编解码器名称（codec_name）；缺失或「N/A」时为 null。
 * @param profile 视频编码 profile；缺失或「N/A」时为 null。
 * @param pixelFormat 像素格式（pix_fmt）；缺失或「N/A」时为 null。
 * @param width 视频宽度，单位像素；正数值，否则为 null。
 * @param height 视频高度，单位像素；正数值，否则为 null。
 * @param frameRate 平均帧率，单位帧/秒（fps），取 avg_frame_rate、回退 r_frame_rate 解析；无法解析时为 null。
 * @param bitrate 整体比特率，单位 bit/s（Long）；优先取 format.bit_rate，缺失时按 size*8/duration 估算，仍不可得则为 null。
 * @param audioTracks 音频流轨道列表，List.copyOf 后的不可变列表；无音频流时为空列表，非 null。
 * @param subtitleTracks 字幕流轨道列表，同样不可变；无字幕流时为空列表，非 null。
 * @param audio 音频文件专属的音频流细节；仅当被探测文件判为音频时构造，视频文件恒为 null。
 * @param videoCoverStreamIndex 视频文件中内嵌封面（attached_pic）流的索引；取值 >= 0，无封面或音频文件时为 null。
 * @param colorTransfer 色彩传递特性（color_transfer）；缺失或「N/A」时为 null。
 * @param probeRevision 产生该元数据的探测逻辑版本号，写入时恒为 PROBE_REVISION；原始 int，无空值。
 *                      MediaIndex.hasCurrentMetadata 与 CompatiblePlayback 以它判断缓存是否过期，不等即触发重新探测。
 */
public record MediaMetadata(
        String container, Double durationSeconds, String videoCodec, String profile, String pixelFormat,
        Integer width, Integer height, Double frameRate, Long bitrate, List<Track> audioTracks,
        List<Track> subtitleTracks, AudioDetails audio, Integer videoCoverStreamIndex, String colorTransfer,
        int probeRevision) {

    // 当前探测逻辑的版本号。MediaProbe 构造本对象时把它写入 probeRevision，并随之序列化进 media.metadata_json；
    // MediaIndex.hasCurrentMetadata 与 CompatiblePlayback 都以此判断缓存是否由当前逻辑产生，不等即触发重新探测。
    // 之所以独立于数据库 SCHEMA 单独递增：当 ffprobe 的解析字段、单位或默认值变化时，只需把此值加一即可让全库
    // 旧元数据失效，无需改动数据库结构或迁移 user_version；取 2 表示当前为第 2 版探测逻辑，改动规则时必须递增。
    static final int PROBE_REVISION = 2;

    /**
     * 音频文件的音频流细节，仅当被探测文件被判为音频（MIME 以 audio/ 开头）时才会构造。
     *
     * <p>与 Track 的区别：Track 描述每一条流，AudioDetails 只取第一条音频流并补充位深与封面流索引，
     * 用于音频文件的封面/详情展示；视频文件的 MediaMetadata.audio 恒为 null，因此本对象只在音频场景出现。
     *
     * <p>各数值字段沿用 MediaProbe 的归一化规则：解析失败、非正值或缺失一律为 null，不写 0 占位。
     *
     * @param codec 音频编解码器名称（codec_name）；缺失或「N/A」时为 null。
     * @param sampleRate 采样率，单位 Hz（sample_rate）；正数值，否则为 null。
     * @param bitsPerSample 位深，单位 bit（优先 bits_per_raw_sample，回退 bits_per_sample）；正数值，否则为 null。
     * @param channels 声道数（channels）；正数值，否则为 null。
     * @param coverStreamIndex 该音频文件内嵌封面（attached_pic）流的索引；取值 >= 0，无封面时为 null。
     */
    public record AudioDetails(String codec, Integer sampleRate, Integer bitsPerSample, Integer channels,
                               Integer coverStreamIndex) {
    }

    /**
     * ffprobe 输出中的单条音频流或字幕流描述，供字幕/音轨选择界面列出可选轨道。
     *
     * <p>由 MediaProbe.track 从每个 stream 节点构造，音频流汇入 audioTracks、字幕流汇入 subtitleTracks；
     * 使用 record 且字段多为可空，是因为 tags 中的 language/title 以及部分流属性常常缺失。
     *
     * @param codec 流的编解码器名称（codec_name）；缺失或「N/A」时为 null。
     * @param language tags.language 语言标签；缺失时为 null。
     * @param title tags.title 轨道标题；缺失时为 null。
     * @param channels 声道数（channels）；正数值，否则为 null。
     * @param streamIndex ffprobe 的流索引；原始 index 小于 0 时记为 null，否则为 >= 0 的整数。
     * @param defaultTrack 是否为默认流（disposition.default 为 1）；原始 boolean，无空值语义。
     */
    public record Track(String codec, String language, String title, Integer channels, Integer streamIndex,
                        boolean defaultTrack) {
    }
}
