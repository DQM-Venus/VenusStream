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

/**
 * CaptionParser 的字幕解析单元测试：验收 SRT/VTT/ASS/LRC 的文本解码、时间轴换算与损坏输入拒绝。
 *
 * <p>【验收层级】纯单元测试：不启动 Spring 容器、不发 HTTP、不连库，直接调用 CaptionParser 的
 * readText/parse；用 @TempDir 提供一次性临时目录存放真实字幕文件（测试后自动清理），未使用
 * @MockitoBean / @DynamicPropertySource——被测类无外部协作依赖。之所以仍写真实文件而非只传
 * 字符串，是为了一并验收 readText 的编码探测与 BOM 处理路径。
 *
 * <p>【为什么这样测】字幕来源编码混杂（GB18030 的 SRT、带 UTF-8 BOM 的 WEBVTT）、时间轴格式各异
 * （毫秒逗号、ASS 的 H:MM:SS.cc、LRC 的多重时间戳与 offset），且必须拒绝无时间轴或区间倒置的
 * 损坏字幕，否则播放器会拿到错误时间轴。测试分别覆盖正常解析、ASS/LRC 复杂语法、损坏输入抛
 * IOException 三类场景。
 */
class CaptionParserTests {

    // 每测试独享的临时目录，用于创建真实字幕文件以验收 readText 的编码/BOM 处理，结束自动清理。
    @TempDir
    Path directory;

    /**
     * 验收 SRT 的 GB18030 旧编码与 WEBVTT 的 UTF-8 BOM 都能被正确解码并还原时间轴。
     * 前置：在 @TempDir 写入 GB18030 中文 .srt（含两行台词与 CRLF）和带 BOM、NOTE 注释、内联标签的 .vtt。
     * 断言意图：SRT 解析为一条 3500–6000ms、文本把两行台词用换行合并的 Cue；VTT 解析为 600250–602500ms、
     * 文本「中文」的 Cue，证明 readText 编码探测、BOM 剥离、多行合并与内联标签清理均生效。
     * @throws Exception 文件写入或解析异常
     */
    @Test
    void parsesTimedTextAndLegacyEncoding() throws Exception {
        Path srt = directory.resolve("字幕.srt");
        // GB18030 编码 + CRLF 行尾：验收 readText 能识别中文旧编码并把多行台词合并为一条 Cue。
        Files.writeString(srt, "1\r\n00:00:03,500 --> 00:00:06,000\r\n第一句\r\n下一行\r\n",
                Charset.forName("GB18030"));
        assertThat(CaptionParser.parse(CaptionParser.readText(srt), "srt"))
                .containsExactly(new CaptionParser.Cue(3500, 6000L, "第一句\n下一行"));

        Path vtt = directory.resolve("声轨.wav.vtt");
        // 带 UTF-8 BOM、NOTE 注释与内联标签的 WEBVTT：验收 BOM 剥离、注释跳过与标签清理。
        Files.writeString(vtt, "\uFEFFWEBVTT\n\nNOTE 备注\n\ncue\n10:00.250 --> 10:02.500 align:start\n<i>中文</i>\n",
                StandardCharsets.UTF_8);
        assertThat(CaptionParser.parse(CaptionParser.readText(vtt), "vtt"))
                .containsExactly(new CaptionParser.Cue(600250, 602500L, "中文"));
    }

    /**
     * 验收 ASS Dialogue 行与 LRC 多重时间戳/offset 的解析。
     * 前置：直接以文本块调用 parse（不落盘），分别给出含换行转义与样式标签、逗号文本的 ASS，
     * 以及带 [offset:+100] 与同一行多个时间戳的 LRC。
     * 断言意图：ASS 产出一条 1200–4000ms、文本把两句用换行连接并保留逗号的 Cue（样式标签被剥离、
     * 换行转义被还原、逗号不误作字段分隔）；LRC 因 offset 整体前移 100ms 并展开为 3 条连续 Cue，
     * 证明重复时间戳被正确切分、空时间戳行被忽略。
     * @throws Exception 解析异常
     */
    @Test
    void readsAssDialogueAndLrcRepeatedTimestamps() throws Exception {
        var ass = CaptionParser.parse("""
                [Events]
                Format: Layer, Start, End, Style, Text
                Dialogue: 0,0:00:01.20,0:00:04.00,Default,{\\i1}第一句\\N第二句,有逗号
                """, "ass");
        assertThat(ass).containsExactly(new CaptionParser.Cue(1200, 4000L, "第一句\n第二句,有逗号"));
        // offset 令全部时间戳前移 100ms；同一行多个时间戳应展开为多条连续区间、空行忽略。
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

    /**
     * 验收损坏字幕被明确拒绝，而非产出错误时间轴或空结果。
     * 前置：无需外部文件，直接传入两组合法格式但内容非法的字符串。
     * 断言意图：没有时间轴的 VTT、以及起点(00:08)晚于终点(00:04)的区间倒置 SRT，都必须抛
     * IOException，防止把不可用字幕静默吞掉后交给播放器。
     */
    @Test
    void rejectsDamagedCaptions() {
        // 无时间轴 / 时间区间倒置：两类典型损坏都应抛 IOException，而不是返回空列表。
        assertThatThrownBy(() -> CaptionParser.parse("没有时间轴", "vtt")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> CaptionParser.parse("00:08.000 --> 00:04.000\n错误区间", "srt"))
                .isInstanceOf(IOException.class);
    }
}
