package com.venus.stream.media;

/**
 * 单个媒体条目在应用层与接口层之间的只读数据传输对象（DTO），由数据库行映射而来。
 *
 * <p>架构位置：MediaIndex.readItem 从 media 表读出一行后构造本对象，供 CatalogController、
 * MediaController 等返回给前端或参与文件夹列表；它不持有文件句柄、不访问数据库，仅携带已计算好的展示与定位信息。
 *
 * <p>设计取舍：用 record 保证不可变，可安全地在查询、缓存与 JSON 序列化之间传递；streamUrl 与 kind 属于
 * 派生字段，在读取时一次性算好随对象返回，避免每个调用方各自拼接地址或重复判断格式；字段刻意与
 * media 表列及 metadata_json 的结构对应，便于 MediaIndex 直接映射。
 *
 * @param id 媒体唯一标识，UUID 字符串，对应 media.id 主键；非空，由 MediaIndex.save 生成。
 * @param title 显示标题，取文件名去掉最后一个扩展名后的部分；非空（media.title 为 NOT NULL）。
 * @param format 文件扩展名/格式标识（如 mp4、mkv、flac）；非空，用于 LibraryFiles.kind 分类与 MIME 判定。
 * @param sizeBytes 文件大小，单位字节（long，非负），对应 media.size_bytes；与 modifiedAt 一起用于判断元数据是否过期。
 * @param modifiedAt 文件最后修改时间，单位 epoch 毫秒（Unix 时间戳毫秒），来自 FileTime.toMillis()；
 *                   与 sizeBytes 共同作为「文件是否变化、是否需重新探测」的依据。
 * @param probeStatus 探测状态，取值 "ready"（成功或无需探测）或 "failed"（metadata 为空且格式不可读时）；非空。
 * @param metadata 结构化探测结果（时长、编码、轨道等）；可为 null，表示 media.metadata_json 为空（如纯文本或未探测），
 *                 此时前端应降级为不展示技术参数。
 * @param streamUrl 流播放相对地址，形如 /api/media/{id}/stream；非空，由 MediaIndex.readItem 依据 id 拼接。
 * @param kind 媒体类别，由 LibraryFiles.kind(format) 派生，取值 video/audio/image/archive/text（未匹配时为 video）；非空。
 */
public record MediaItem(
        String id, String title, String format, long sizeBytes, long modifiedAt,
        String probeStatus, MediaMetadata metadata, String streamUrl, String kind) {
}
