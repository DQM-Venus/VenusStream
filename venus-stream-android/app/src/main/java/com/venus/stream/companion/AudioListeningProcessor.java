package com.venus.stream.companion;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

@OptIn(markerClass = UnstableApi.class)
final class AudioListeningProcessor extends BaseAudioProcessor {
    private final AudioListeningDsp dsp = new AudioListeningDsp();
    private volatile AudioListeningMode mode = AudioListeningMode.ORIGINAL;

    void setMode(AudioListeningMode mode) {
        this.mode = mode;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat input) {
        // 处理器持续接在 PCM 链路上，切换听感时可在相邻音频缓冲之间渐变。
        return input.encoding == C.ENCODING_PCM_16BIT && input.sampleRate > 0
                && (input.channelCount == 1 || input.channelCount == 2) ? input : AudioFormat.NOT_SET;
    }

    @Override
    protected void onFlush() {
        if (outputAudioFormat != AudioFormat.NOT_SET) {
            dsp.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount, mode);
        }
    }

    @Override
    public void queueInput(ByteBuffer input) {
        // 处理链排空时可能传入共用的空缓冲区，无需复制。
        if (!input.hasRemaining()) return;
        ByteBuffer output = replaceOutputBuffer(input.remaining()).order(ByteOrder.LITTLE_ENDIAN);
        dsp.process(input.order(ByteOrder.LITTLE_ENDIAN), output, mode);
        output.flip();
    }
}
