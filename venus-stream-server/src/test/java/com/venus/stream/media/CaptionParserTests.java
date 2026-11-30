package com.venus.stream.media;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CaptionParserTests {

    @TempDir
    Path directory;

    @Test
    void parsesTimedTextAndLegacyEncoding() throws Exception {
        Path srt = directory.resolve("字幕.srt");
        Files.writeString(srt, "1\r\n00:00:03,500 --> 00:00:06,000\r\n第一句\r\n下一行\r\n",
                Charset.forName("GB18030"));
        assertThat(CaptionParser.parse(CaptionParser.readText(srt), "srt"))
                .containsExactly(new CaptionParser.Cue(3500, 6000L, "第一句\n下一行"));

        Path vtt = directory.resolve("声轨.wav.vtt");
        Files.writeString(vtt, "\uFEFFWEBVTT\n\nNOTE 备注\n\ncue\n10:00.250 --> 10:02.500 align:start\n<i>中文</i>\n",
                StandardCharsets.UTF_8);
        assertThat(CaptionParser.parse(CaptionParser.readText(vtt), "vtt"))
                .containsExactly(new CaptionParser.Cue(600250, 602500L, "中文"));
    }

    @Test
    void readsAssDialogueAndLrcRepeatedTimestamps() throws Exception {
        var ass = CaptionParser.parse("""
                [Events]
                Format: Layer, Start, End, Style, Text
                Dialogue: 0,0:00:01.20,0:00:04.00,Default,{\\i1}第一句\\N第二句,有逗号
                """, "ass");
        assertThat(ass).containsExactly(new CaptionParser.Cue(1200, 4000L, "第一句\n第二句,有逗号"));
        var lrc = CaptionParser.parse("""
                [offset:+100]
                [00:01.20] [00:04.00]第一句
                [00:02.00]<00:02.00>第二句
                [00:06.00]
                """, "lrc");
        assertThat(lrc).containsExactly(
                new CaptionParser.Cue(1100, 1900L, "第一句"),
                new CaptionParser.Cue(1900, 3900L, "第二句"),
                new CaptionParser.Cue(3900, 5900L, "第一句"));
    }

    @Test
    void rejectsDamagedCaptions() {
        assertThatThrownBy(() -> CaptionParser.parse("没有时间轴", "vtt")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> CaptionParser.parse("00:08.000 --> 00:04.000\n错误区间", "srt"))
                .isInstanceOf(IOException.class);
    }
}
