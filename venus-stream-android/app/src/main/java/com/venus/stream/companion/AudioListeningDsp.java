package com.venus.stream.companion;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** 按帧处理单声道或立体声 PCM，所有检测与增益决定都由两声道共享。 */
final class AudioListeningDsp {
    private static final float PCM_SCALE = 32768f;
    private static final float NIGHT_THRESHOLD = 0.20f;
    private static final float NIGHT_PEAK = 0.60f;

    private final float[] bandState1 = new float[2];
    private final float[] bandState2 = new float[2];
    private int channels;
    private float bandB0;
    private float bandA1;
    private float bandA2;
    private float softAttack;
    private float softRelease;
    private float nightAttack;
    private float nightRelease;
    private float fadeStep;
    private float bandEnvelope;
    private float fullEnvelope;
    private float nightGain = 1f;
    private float softMix;
    private float nightMix;

    void configure(int sampleRate, int channels, AudioListeningMode mode) {
        this.channels = channels;
        double radians = 2 * Math.PI * Math.min(6300, sampleRate * 0.35) / sampleRate;
        double alpha = Math.sin(radians) / 2.4;
        bandB0 = (float) (alpha / (1 + alpha));
        bandA1 = (float) (-2 * Math.cos(radians) / (1 + alpha));
        bandA2 = (float) ((1 - alpha) / (1 + alpha));
        softAttack = smoothing(sampleRate, 0.002);
        softRelease = smoothing(sampleRate, 0.065);
        nightAttack = smoothing(sampleRate, 0.002);
        nightRelease = smoothing(sampleRate, 0.18);
        fadeStep = 1f / (sampleRate * 0.025f);
        softMix = mode == AudioListeningMode.SOFT ? 1f : 0f;
        nightMix = mode == AudioListeningMode.NIGHT ? 1f : 0f;
        resetSoft();
        nightGain = 1f;
    }

    void process(ByteBuffer input, ByteBuffer output, AudioListeningMode mode) {
        if (mode == AudioListeningMode.ORIGINAL && softMix == 0f && nightMix == 0f) {
            output.put(input);
            return;
        }
        boolean soft = mode == AudioListeningMode.SOFT;
        boolean night = mode == AudioListeningMode.NIGHT;
        if (soft && softMix == 0f) resetSoft();
        if (night && nightMix == 0f) nightGain = 1f;

        boolean stereo = channels == 2;
        int frameBytes = channels * Short.BYTES;
        while (input.remaining() >= frameBytes) {
            float left = input.getShort() / PCM_SCALE;
            float right = stereo ? input.getShort() / PCM_SCALE : 0f;
            float peak = Math.max(Math.abs(left), Math.abs(right));
            softMix = fade(softMix, soft);
            nightMix = fade(nightMix, night);
            float leftBand = 0f;
            float rightBand = 0f;
            float softReduction = 0f;
            if (softMix > 0f) {
                leftBand = sibilance(left, 0);
                rightBand = stereo ? sibilance(right, 1) : 0f;
                softReduction = sibilanceReduction(peak, Math.max(Math.abs(leftBand), Math.abs(rightBand))) * softMix;
            }
            float gain = nightMix > 0f ? 1f - (1f - nightGain(peak)) * nightMix : 1f;
            float leftOut = left * gain - leftBand * softReduction;
            float rightOut = right * gain - rightBand * softReduction;
            float headroom = Math.max(1f, Math.max(Math.abs(leftOut), Math.abs(rightOut)));
            output.putShort(pcm16(leftOut / headroom));
            if (stereo) output.putShort(pcm16(rightOut / headroom));
        }
        output.put(input);
    }

    private float sibilance(float sample, int channel) {
        float result = sample * bandB0 + bandState1[channel];
        bandState1[channel] = bandState2[channel] - bandA1 * result;
        bandState2[channel] = -sample * bandB0 - bandA2 * result;
        return result;
    }

    private float sibilanceReduction(float peak, float bandPeak) {
        bandEnvelope = approach(bandEnvelope, bandPeak, bandPeak > bandEnvelope ? softAttack : softRelease);
        fullEnvelope = approach(fullEnvelope, peak, peak > fullEnvelope ? softAttack : softRelease);
        // 同时判断高频绝对电平和占比，只有明显的高频突起才衰减。
        float strength = Math.min(0.28f, Math.max(0f, (bandEnvelope - 0.018f) * 3f));
        float proportion = bandEnvelope / Math.max(0.018f, fullEnvelope);
        return strength * Math.min(1f, Math.max(0f, (proportion - 0.38f) * 2.6f));
    }

    private float nightGain(float peak) {
        float target = peak > NIGHT_THRESHOLD ? (NIGHT_THRESHOLD + (peak - NIGHT_THRESHOLD) * 0.5f) / peak : 1f;
        nightGain = approach(nightGain, target, target < nightGain ? nightAttack : nightRelease);
        // 短促尖峰先受限，随后平滑恢复。安静信号的增益始终在原电平或以下。
        if (peak * nightGain > NIGHT_PEAK) nightGain = NIGHT_PEAK / peak;
        return nightGain;
    }

    private void resetSoft() {
        Arrays.fill(bandState1, 0f);
        Arrays.fill(bandState2, 0f);
        bandEnvelope = fullEnvelope = 0f;
    }

    private float fade(float mix, boolean enabled) {
        return enabled ? Math.min(1f, mix + fadeStep) : Math.max(0f, mix - fadeStep);
    }

    private static float smoothing(int sampleRate, double seconds) {
        return (float) -Math.expm1(-1 / (sampleRate * seconds));
    }

    private static float approach(float value, float target, float coefficient) {
        return value + (target - value) * coefficient;
    }

    private static short pcm16(float value) {
        return (short) Math.round(Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value * PCM_SCALE)));
    }
}
