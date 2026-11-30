package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 音频播放相关的 REST 控制器：提供「音频上下文」与「外挂字幕内容」两个只读端点。
 *
 * <p>架构位置：Spring {@code @RestController}，挂载在 /api/media/{id} 下；依赖 {@link MediaIndex}
 * 把 id 解析成库内相对路径并列出同目录音频轨、{@link FolderIndex} 定位所在文件夹 id、
 * {@link LibraryFiles} 把相对路径安全解析为真实文件并校验 MIME、{@link AudioSidecars} 扫描外挂字幕、
 * {@link CaptionParser} 解析字幕文本；返回给前端/Android 的是同一套 AudioContext 与 Cue。
 *
 * <p>关键取舍：context 返回「上一曲/下一曲 id + 字幕轨列表」，前后曲直接取 MediaIndex.audioIn 给出的
 * 自然顺序相邻项，而非在控制器里重新排序；caption 端点只接受由 AudioSidecars 生成的 trackId，
 * 通过「重新扫描字幕列表再按 id 过滤」把 trackId 映射到文件路径——不直接把客户端给的路径拿来读，
 * 这是防路径越权的关键：trackId 不在当前音频的合法候选里就返回 404。
 *
 * <p>约束：两个端点都用 CacheControl.noStore() 禁止缓存（进度与字幕随文件变化）；本类未附加方法级
 * 鉴权注解，沿用应用全局的安全配置对接口的保护；所有失败统一转成 ResponseStatusException。
 */
@RestController
@RequestMapping("/api/media/{id}")
class AudioController {

    /** 把相对路径安全解析为库内真实文件并校验 MIME 的工具。 */
    private final LibraryFiles files;
    /** 媒体索引：id↔相对路径映射，以及同目录音频轨的自然顺序列表。 */
    private final MediaIndex index;
    /** 文件夹索引：由父目录路径查出文件夹 id。 */
    private final FolderIndex folders;

    /**
     * 构造注入文件工具与两个索引。
     * @param files 路径解析与 MIME 校验工具。
     * @param index 媒体索引。
     * @param folders 文件夹索引。
     */
    AudioController(LibraryFiles files, MediaIndex index, FolderIndex folders) {
        this.files = files;
        this.index = index;
        this.folders = folders;
    }

    /**
     * GET /api/media/{id}/audio：返回音频播放上下文（所在文件夹、上一曲/下一曲、可用字幕轨）。
     *
     * <p>用 MediaIndex.audioIn(parent) 取同目录音频的自然顺序列表，线性定位当前 id 后取相邻项作为
     * previous/next；字幕轨由 AudioSidecars 扫描后只暴露 track 元数据，不暴露真实文件路径。
     *
     * <p>鉴权：本类未声明方法级鉴权注解，沿用全局安全配置；幂等性：GET 只读、可重复调用，
     * 结果随媒体状态稳定，无副作用。
     *
     * @param id 音频媒体 id（路径变量）。
     * @return 200 OK + AudioContext，带 Cache-Control: no-store。
     * @throws ResponseStatusException 404：id 不存在、非音频文件或当前 id 不在同目录音频列表中。
     */
    @GetMapping("/audio")
    ResponseEntity<AudioContext> context(@PathVariable String id) {
        // id→库内相对路径；找不到即 404，后续所有文件访问都基于该相对路径。
        String relative = index.findPath(id).orElseThrow(AudioController::missingAudio);
        // 解析并二次校验为真实音频文件（MIME 以 audio/ 开头），目录穿越防护在此收口。
        Path file = audioFile(relative);
        String parent = FolderIndex.parentOf(relative);
        // 同目录音频按索引维护的自然顺序返回，前后曲直接取相邻项，无需控制器再排序。
        List<MediaIndex.AudioReference> tracks = index.audioIn(parent);
        // 线性定位当前曲目下标；不在列表内说明索引与 id 不一致，按 404 处理。
        int current = 0;
        while (current < tracks.size() && !tracks.get(current).id().equals(id)) current++;
        if (current == tracks.size()) throw missingAudio();
        String folderId = folders.findPath(parent).map(FolderIndex.Folder::id).orElse(null);
        // 首/尾曲目的相邻项为 null：不跨文件夹循环，前端据此禁用上/下一曲按钮。
        String previous = current > 0 ? tracks.get(current - 1).id() : null;
        String next = current + 1 < tracks.size() ? tracks.get(current + 1).id() : null;
        // no-store 防止缓存过期的播放上下文；响应体只含 track 元数据，不含真实路径。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                new AudioContext(folderId, previous, next, captions(file).stream().map(AudioSidecars.CaptionFile::track).toList()));
    }

    /**
     * GET /api/media/{id}/captions/{trackId}：返回指定外挂字幕轨解析后的 cue 列表。
     *
     * <p>trackId 到文件路径的映射与越权校验：先由 id 定位音频文件，再让 AudioSidecars 重新扫描该
     * 音频的合法字幕候选，只有 trackId 命中其中一个候选才取其 path 交给 CaptionParser 解析；客户端
     * 无法直接传入任意路径，越权或伪造的 trackId 一律 404。
     *
     * <p>鉴权：沿用全局安全配置（本类无方法级鉴权注解）；幂等性：GET 只读、可重复调用。
     *
     * @param id 音频媒体 id（路径变量）。
     * @param trackId AudioSidecars 生成的字幕轨 id（UUID），必须属于当前音频的候选列表。
     * @return 200 OK + 按时间升序的 cue 列表，带 Cache-Control: no-store。
     * @throws ResponseStatusException 404：音频不存在或 trackId 无效；422：字幕格式错误、无法读取或空/超量。
     */
    @GetMapping("/captions/{trackId}")
    ResponseEntity<List<CaptionParser.Cue>> caption(@PathVariable String id, @PathVariable String trackId) {
        // 先确认 id 对应真实音频文件，再在其候选字幕里查找，杜绝跨音频引用字幕。
        Path file = audioFile(index.findPath(id).orElseThrow(AudioController::missingAudio));
        // 重新扫描当前音频的合法候选并按 trackId 过滤：这是 trackId→path 的唯一映射与越权校验点。
        var track = captions(file).stream().filter(option -> option.track().id().equals(trackId)).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到此字幕。"));
        try {
            // 用候选自带的真实路径与格式读取解析；readText 处理编码，parse 校验大小/条数并排序。
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
                    CaptionParser.parse(CaptionParser.readText(track.path()), track.track().format()));
        } catch (IOException exception) {
            // 读取/解析失败统一转 422，不把 IO 细节暴露给客户端。
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "字幕格式不正确或文件无法读取。");
        }
    }

    /**
     * 把相对路径解析为音频真实文件，并再次校验其 MIME 以 audio/ 开头。
     *
     * @param relative 媒体库内相对路径。
     * @return 通过校验的音频文件路径。
     * @throws ResponseStatusException 404：路径不存在、非音频、IO 失败或越出媒体库时统一返回。
     */
    private Path audioFile(String relative) {
        try {
            // LibraryFiles.find 内部做 resolve+normalize+startsWith 与 toRealPath 双重校验；这里再以 MIME 过滤非音频。
            return files.find(relative).filter(file -> file.mimeType().startsWith("audio/"))
                    .orElseThrow(AudioController::missingAudio).path();
        } catch (IOException exception) {
            throw missingAudio();
        }
    }

    /**
     * 扫描音频的外挂字幕候选；扫描中的 IO 异常静默降级为空列表，不影响音频播放。
     *
     * @param file 音频真实文件路径。
     * @return 字幕候选列表；根目录不可读时为空列表（字幕属可选增强）。
     */
    private List<AudioSidecars.CaptionFile> captions(Path file) {
        try {
            // 传入媒体库根以约束专辑回溯边界；候选的路径/大小校验由 AudioSidecars 负责。
            return AudioSidecars.captions(file, files.root());
        } catch (IOException exception) {
            return List.of();
        }
    }

    /** 构造统一的 404「找不到该音频」异常，供各失败分支复用，避免暴露具体失败原因。 */
    private static ResponseStatusException missingAudio() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该音频。");
    }

    /** 音频上下文：所在文件夹 id、上一曲/下一曲 id（首尾可为 null）、可用字幕轨列表。 */
    record AudioContext(String folderId, String previousId, String nextId, List<AudioSidecars.CaptionTrack> captions) {
    }
}
