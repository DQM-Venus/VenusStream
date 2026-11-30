package com.venus.stream.media;

import java.security.Principal;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 兼容播放的 REST 控制器，把 HTTP 请求映射到 CompatiblePlayback 的会话操作。
 * <p>位于最外层 Web 层，统一挂在 /api/media/{mediaId}/compatible 下，四个端点分别负责
 * 创建会话、查询状态、取消会话、读取 HLS 分片。它把 Spring Security 注入的 Principal 名称作为
 * 会话归属者，连同 mediaId、会话 id 一并下传，由 CompatiblePlayback.require 做归属校验，
 * 保证用户只能访问自己创建的会话。所有响应都带 Cache-Control: no-store，
 * 避免播放状态与分片被代理或浏览器缓存，导致读到过期的播放列表。
 * <p>本控制器不含业务逻辑：只做参数绑定、状态码与 Content-Type 设置，编码、缓存、超时等
 * 复杂状态机全部委托给 CompatiblePlayback，保持 Web 层轻薄、便于服务端独立演进。
 */
@RestController
@RequestMapping("/api/media/{mediaId}/compatible")
class CompatiblePlaybackController {
    /** 兼容播放服务，承载会话状态机、编码调度与缓存管理；本控制器所有端点都委托给它。 */
    private final CompatiblePlayback playback;

    /**
     * @param playback 兼容播放服务实例
     */
    CompatiblePlaybackController(CompatiblePlayback playback) {
        this.playback = playback;
    }

    /**
     * POST 创建兼容播放会话。
     * <p>成功返回 202 Accepted：会话已入队、尚未就绪，前端应拿返回的 id 轮询 GET 状态。
     * 该操作非幂等：每次调用都会新建一个会话与编码任务。会话归属绑定到当前 Principal，
     * 后续查询、取消、读取分片都必须带相同的 mediaId、id 与用户身份。
     *
     * @param mediaId 路径中的媒体 id
     * @param owner   当前登录用户（Principal），作为会话归属者
     * @param input   请求体：档位、起播点、音轨等播放选项
     * @return 202 响应，body 为初始 State（phase 为 queued、playlistUrl 为 null）
     */
    @PostMapping
    ResponseEntity<CompatiblePlayback.State> create(@PathVariable String mediaId, Principal owner,
                                                     @RequestBody CompatiblePlayback.Start input) {
        // 202 表示任务已接受但尚未完成；no-store 禁止缓存这份状态响应。
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                // 把 Principal 名称作为 owner 下传，与 mediaId 一起绑定会话归属。
                .body(playback.create(mediaId, owner.getName(), input));
    }

    /**
     * GET 查询会话当前状态，供前端轮询。
     * <p>成功返回 200 OK，body 为 State。幂等：只读取状态并刷新会话活跃时间，不产生新任务。
     * 未就绪时 phase 为 queued 或 encoding、playlistUrl 为 null；就绪后 phase 为 ready 并给出
     * index.m3u8 地址；失败时 phase 为 failed 并携带 error。mediaId、id 与用户归属任一不符均返回 404。
     *
     * @param mediaId 路径中的媒体 id，须与会话绑定一致
     * @param id      会话 id
     * @param owner   当前登录用户，用于归属校验
     * @return 200 响应，body 为会话状态快照
     */
    @GetMapping("/{id}")
    ResponseEntity<CompatiblePlayback.State> status(@PathVariable String mediaId, @PathVariable String id, Principal owner) {
        // 200 返回当前状态；no-store 保证每次轮询都拿到最新相位、不命中缓存。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(playback.status(mediaId, owner.getName(), id));
    }

    /**
     * DELETE 取消会话，成功返回 204 No Content。
     * <p>幂等：会话不存在或归属不符时静默忽略、仍返回 204，重复调用不会产生额外副作用。
     * 同样要求 mediaId、id 与当前用户三者匹配，避免误关他人会话。
     *
     * @param mediaId 路径中的媒体 id
     * @param id      会话 id
     * @param owner   当前登录用户
     * @return 204 空响应体
     */
    @DeleteMapping("/{id}")
    ResponseEntity<Void> cancel(@PathVariable String mediaId, @PathVariable String id, Principal owner) {
        // 触发取消（强杀 FFmpeg、摘除队列任务）；归属不匹配时服务内部静默忽略。
        playback.cancel(mediaId, owner.getName(), id);
        // 204 无响应体，符合 DELETE 语义。
        return ResponseEntity.noContent().build();
    }

    /**
     * GET 读取 HLS 播放列表或分片文件。
     * <p>成功返回 200 OK，body 为对应文件的 FileSystemResource。幂等：只读文件、不改会话状态。
     * name 由 playback.asset 用白名单校验，并完成 mediaId、id、用户归属校验；文件尚未生成（会话未就绪）
     * 时返回 404，前端应继续轮询状态而非反复拉分片。Content-Type 按扩展名区分 ts、m3u8 与 mp4。
     *
     * @param mediaId 路径中的媒体 id
     * @param id      会话 id
     * @param name    资源名：index.m3u8、init.mp4 或 segment-六位序号.ts 与 m4s
     * @param owner   当前登录用户，用于归属校验
     * @return 200 响应，body 为文件资源
     */
    @GetMapping("/{id}/{name}")
    ResponseEntity<FileSystemResource> asset(@PathVariable String mediaId, @PathVariable String id,
                                               @PathVariable String name, Principal owner) {
        // 白名单校验分片名并完成归属校验，返回缓存目录内真实路径；未就绪、越权或文件不存在时抛 404。
        var path = playback.asset(mediaId, owner.getName(), id, name);
        // 按扩展名设 Content-Type：ts 为 video/mp2t、m3u8 为 HLS 播放列表、其余（init.mp4 与 m4s）按 mp4。
        String type = name.endsWith(".ts") ? "video/mp2t"
                : name.endsWith(".m3u8") ? "application/vnd.apple.mpegurl" : "video/mp4";
        // 200 输出文件；no-store 防止播放器复用到已被替换的旧分片。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                // 显式解析 MIME，避免 hls.js 或 Media3 因类型不明拒绝加载。
                .contentType(MediaType.parseMediaType(type))
                // 以 FileSystemResource 回传，交给 Spring 处理字节范围等文件响应细节。
                .body(new FileSystemResource(path));
    }
}
