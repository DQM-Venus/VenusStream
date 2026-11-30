package com.venus.stream.media;

import java.util.List;

public record MediaMetadata(
        String container, Double durationSeconds, String videoCodec, String profile, String pixelFormat,
        Integer width, Integer height, Double frameRate, Long bitrate, List<Track> audioTracks,
        List<Track> subtitleTracks, AudioDetails audio, Integer videoCoverStreamIndex, String colorTransfer,
        int probeRevision) {

    static final int PROBE_REVISION = 2;

    public record AudioDetails(String codec, Integer sampleRate, Integer bitsPerSample, Integer channels,
                               Integer coverStreamIndex) {
    }

    public record Track(String codec, String language, String title, Integer channels, Integer streamIndex,
                        boolean defaultTrack) {
    }
}
