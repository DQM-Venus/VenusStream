package com.venus.stream;

import java.nio.file.Path;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("venus")
public record VenusProperties(Path mediaRoot, Path dataDir, String ffprobe, Duration probeTimeout, String samplePath,
                              String ffmpeg, boolean lanHttp) {

    public VenusProperties {
        if (probeTimeout.isZero() || probeTimeout.isNegative()) {
            throw new IllegalArgumentException("媒体探测超时必须大于零。");
        }
    }

    public boolean sampleMode() {
        return samplePath != null && !samplePath.isBlank();
    }
}
