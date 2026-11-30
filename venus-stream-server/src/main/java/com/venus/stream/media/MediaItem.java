package com.venus.stream.media;

public record MediaItem(
        String id, String title, String format, long sizeBytes, long modifiedAt,
        String probeStatus, MediaMetadata metadata, String streamUrl, String kind) {
}
