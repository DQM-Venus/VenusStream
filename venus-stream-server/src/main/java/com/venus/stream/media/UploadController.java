package com.venus.stream.media;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import me.desair.tus.server.TusFileUploadService;
import me.desair.tus.server.exception.TusException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * tus 断点续传与「发布」的 HTTP 控制器：承接 tus 协议标准方法，并把上传完成的缓存文件经 ffprobe
 * 校验、NTFS 硬链接落到媒体目录、登记索引，最终纳入媒体库。
 *
 * <p>【架构位置】Web 层入口，映射 /api/uploads 及其子路径；协作 StorageService（可写范围、目标路径、
 * WORK_DIR 暂存目录）、LibraryScan（登记发布索引）、MediaProbe（ffprobe 元数据探测）、JdbcTemplate
 * （completed_upload 幂等表）与 me.desair.tus 的 TusFileUploadService（分片存储/续传）。与
 * StorageController 共用 StorageService，从而共享同一套可写范围与路径校验。
 *
 * <p>【tus 状态机与关键约束】单一 transfer 方法统一处理 POST（创建上传）、PATCH（按 Upload-Offset
 * 追加分片/续传）、HEAD（查询 Upload-Offset）、OPTIONS（能力声明）、DELETE（删除上传），状态推进交给
 * tus 库；principal.getName() 作为 owner 隔离不同用户上传。单文件上限 64 GiB（MAX_BYTES），创建时
 * 校验 Upload-Length 与磁盘可用空间；上传记录 2 天过期并在服务初始化时 cleanup。发布端点 /complete
 * 用 completed_upload 表做幂等，网络重试/重复点击不会二次发布或二次登记索引。
 *
 * <p>【为什么这样设计】这是 Windows 上的私人媒体库，上传可能长达数十 GiB，必须用 tus 支持断点续传；
 * 成品与暂存目录同处可写子树、同卷，发布才能用 NTFS 硬链接零拷贝落地、一次可见。发布链路刻意串行化为
 * ffprobe 校验 → 复制为 .part → 长度核对 → createLink 硬链接 → isSameFile 校验 → registerPublished
 * 登记 → 写幂等标记 → 清理，任何一步失败都不会把半成品暴露到媒体目录。扩展名白名单、upload id 正则、
 * Upload-Metadata 长度限制都是为把不可信输入挡在文件系统之外。
 */
@RestController
class UploadController {

    // 单文件上限 64 GiB（64 << 30 字节）：与 tus withMaxUploadSize、length() 共用同一常量；
    // 取 64 GiB 是 NTFS 单文件与实际媒资体积的折中，也避免超大稀疏文件耗尽磁盘。
    private static final long MAX_BYTES = 64L << 30;
    // tus 端点基址：POST 创建、/{id} 续传与 /{id}/complete 发布都基于此常量拼接，避免字符串漂移。
    private static final String ENDPOINT = "/api/uploads";

    // 访问 completed_upload 幂等表，判定某 upload id 是否已发布。
    private final JdbcTemplate jdbc;
    // 解析可写范围、目标路径与 WORK_DIR 暂存目录，是上传落点的唯一来源。
    private final StorageService storage;
    // 发布成功后把媒体条目（含文件身份与元数据）即时登记进索引。
    private final LibraryScan scan;
    // ffprobe 封装：发布前校验文件确有可读取的音/视频流。
    private final MediaProbe probe;
    // tus 服务为懒加载单例，随暂存目录变化而重建；字段非 final，但由 synchronized 方法保护。
    private TusFileUploadService service;
    // 当前 service 绑定的暂存目录，用于判断可写范围切换后是否需要重建服务。
    private Path stagePath;

    /**
     * 由 Spring 注入四个协作者；tus 服务与暂存目录延迟到首次请求 uploadService() 时初始化。
     * @param jdbc 访问 completed_upload 幂等表
     * @param storage 可写范围与路径解析
     * @param scan 发布索引登记
     * @param probe 媒体流探测
     */
    UploadController(JdbcTemplate jdbc, StorageService storage, LibraryScan scan, MediaProbe probe) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.scan = scan;
        this.probe = probe;
    }

    /**
     * tus 协议统一入口：映射 /api/uploads（POST 创建）与 /api/uploads/{id}（PATCH/HEAD/OPTIONS/DELETE），
     * 方法集合显式限定为 tus 标准五种，避免其它动词误入；具体状态推进交给 tus 库 process()。
     * <p>POST 语义：解析 Upload-Metadata 得 filename/folderId，检查同名冲突，用 Upload-Length 校验
     * 1 字节..64 GiB 并核对磁盘可用空间（要求可用空间的一半 ≥ 文件长度，为分片与 .part 留余量）。
     * PATCH 按 Upload-Offset 追加分片并支持断点续传；HEAD 返回当前 Upload-Offset；OPTIONS 声明 tus
     * 能力；DELETE 丢弃上传。Upload-Offset/Upload-Length/Upload-Metadata 头的读写均由 tus 库处理。
     * @param request 原始 tus 请求（含各 Upload-* 头）
     * @param response 由 tus 库写入 tus 响应头与状态码
     * @param principal 已认证主体，其 name 作为 owner 隔离上传（鉴权由上层过滤器保证）
     * @throws IOException 暂存目录/磁盘/IO 异常
     * @throws ResponseStatusException 同名 409 / 长度越界 413 / 空间不足 507 / 元数据非法 400
     */
    @RequestMapping(path = {ENDPOINT, ENDPOINT + "/{id}"}, method = {
            RequestMethod.POST, RequestMethod.PATCH, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.DELETE
    })
    void transfer(HttpServletRequest request, HttpServletResponse response, Principal principal) throws IOException {
        // 每次请求都重新取当前可写子树下的 WORK_DIR 暂存目录，范围被重选后会自动切换。
        Path stage = storage.uploadStorage();
        // 仅对「在基址上 POST 创建」做前置校验；续传/查询/删除不重复检查长度与空间。
        if (request.getRequestURI().equals(ENDPOINT) && request.getMethod().equals("POST")) {
            // Upload-Metadata 为逗号分隔的「键 + 空格 + Base64 值」，解析出 filename / folderId。
            Map<String, String> metadata = metadata(request.getHeader("Upload-Metadata"));
            // 由元数据解析并校验目标路径（扩展名白名单 + checkedName + 可写范围）。
            Path target = target(metadata);
            // 创建阶段即拒绝同名（NOFOLLOW_LINKS 连悬空软链也视为存在），避免发布时才冲突。
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw conflict();
            }
            // Upload-Length 决定总长度，必须在 1 字节..64 GiB，且磁盘要留得下。
            long length = length(request.getHeader("Upload-Length"));
            // 可用空间一半仍小于文件长度即判 507：为 tus 分片、.part 与发布期双份占用留余量。
            if (Files.getFileStore(stage).getUsableSpace() / 2 < length) {
                throw new ResponseStatusException(HttpStatus.INSUFFICIENT_STORAGE, "磁盘剩余空间不足。");
            }
        }
        // 状态机交给 tus 库；owner 用主体名，保证不同用户的上传互不串读/串写。
        uploadService(stage).process(request, response, principal.getName());
    }

    /**
     * POST /api/uploads/{id}/complete：把一个已传完的 tus 上传发布为媒体库正式文件。
     * synchronized 串行化同一实例的发布，配合 completed_upload 表实现幂等：已发布过的 id 直接
     * 返回 204，避免网络重试/重复点击造成二次硬链接或二次索引登记。
     * <p>完整流程：校验 id 格式 → 查幂等表 → 取 tus UploadInfo（必须传完且长度已知）→ 解析目标
     * 与 .part 暂存名 → 目标不存在时把已上传字节复制为 .part → 核对 .part 长度与声明长度 → ffprobe
     * 校验可读取的音/视频流 → NTFS createLink 把 .part 硬链接到媒体目录（同名即 409）→ isSameFile
     * 确认硬链接生效 → registerPublished 登记索引 → 写幂等标记 → 删除 .part 并清理 tus 记录。
     * @param id tus 上传 id，必须为 36 位十六进制/连字符形式的 UUID 字符串
     * @param principal 已认证主体，其 name 作为 owner 读取 tus 上传
     * @return 204 表示发布成功或此前已发布（幂等命中）
     * @throws ResponseStatusException id 非法 404 / 上传未完成或失效 409 / 长度不符 409 /
     *         目标同名 409 / 无可用媒体流 422 / 扩展名或名称非法 400
     * @throws IOException 文件与硬链接 IO 失败；InterruptedException 探测被中断；TusException tus 库异常
     */
    @PostMapping(ENDPOINT + "/{id}/complete")
    synchronized ResponseEntity<Void> complete(@PathVariable String id, Principal principal)
            throws IOException, InterruptedException, TusException {
        // upload id 正则只允许 36 位 UUID（十六进制与连字符），挡掉路径穿越与任意字符串。
        if (!id.matches("[0-9a-fA-F-]{36}")) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到上传任务。");
        }
        // completed_upload 幂等表：同一 id 已发布过就直接 204，重试不会重复发布或重复登记索引。
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM completed_upload WHERE id=?)",
                Boolean.class, id))) {
            return ResponseEntity.noContent().build();
        }
        Path stage = storage.uploadStorage();
        TusFileUploadService tus = uploadService(stage);
        String url = ENDPOINT + "/" + id;
        // 取 tus 记录时用主体名作 owner，防止读到/发布别人的上传。
        String owner = principal.getName();
        var info = tus.getUploadInfo(url, owner);
        // 只接受「已完成且长度已知」的上传；仍在传或过期失效都拒绝发布。
        if (info == null || info.isUploadInProgress() || info.getLength() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上传还未完成或已失效。");
        }
        Path target = target(info.getMetadata());
        // .part 是发布前在暂存目录里的实体文件，target 是媒体目录里的最终硬链接路径。
        Path part = stage.resolve("release-" + id + ".part");
        // 允许 target 已存在的情况：仅当它与本 .part 已是同一文件（上次发布残留）才继续，否则判同名冲突。
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !(Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(target, part))) {
            throw conflict();
        }
        // target 不存在时，把 tus 已上传字节复制成 .part，作为后续探测与硬链接的源。
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(part);
            try (var input = tus.getUploadedBytes(url, owner)) {
                Files.copy(input, part);
            }
        }
        // 发布前核对实际字节数与 UploadInfo 声明长度一致，杜绝不完整文件入库。
        if (Files.size(part) != info.getLength()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上传后的文件长度不匹配。");
        }
        MediaMetadata metadata;
        // 按目标扩展名推断 MIME 交给 ffprobe；.part 后缀不影响探测类型的判定。
        String mimeType = LibraryFiles.mimeType(target);
        try {
            // 临时文件以 .part 结尾，按已校验的目标名称选择探测类型。
            metadata = probe.read(part, mimeType);
            // 探测失败按音频/视频给出 422，说明文件里没有可读取的媒体流，不入库。
        } catch (IOException exception) {
            String kind = mimeType.startsWith("audio/") ? "音频" : "视频";
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "上传的文件中没有可读取的" + kind + "流。");
        }
        // target 不存在才创建硬链接：NTFS 硬链接要求 .part 与目标同卷，成功后两个名字指向同一数据；
        // 仅 FileAlreadyExistsException 转 409，跨卷或文件系统不支持等其它失败以 IOException 上抛，
        // 保留 .part 与 tus 记录供重试，不静默降级为复制，避免半成品被误当发布成功。
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            try {
                // NTFS 在创建硬链接时拒绝同名目标，已上传的视频因此一次性可见。
                Files.createLink(target, part);
            } catch (FileAlreadyExistsException exception) {
                throw conflict();
            }
        }
        // isSameFile 兜底校验：确认 target 与 .part 确为同一文件（硬链接生效），否则拒绝发布。
        if (!Files.isSameFile(target, part)) {
            throw conflict();
        }
        // 登记索引（含文件身份与元数据），让新文件无需等全量扫描即可见。
        scan.registerPublished(target, storage.relative(target), metadata);
        // 写幂等标记：即使后续清理失败，重试也会在方法开头命中 completed_upload 直接返回。
        jdbc.update("INSERT INTO completed_upload(id) VALUES (?)", id);
        // 成品已由硬链接指向同一数据，删除 .part 名并 deleteUpload 清理 tus 记录，释放暂存占用。
        Files.deleteIfExists(part);
        tus.deleteUpload(url, owner);
        return ResponseEntity.noContent().build();
    }

    /**
     * 把 tus 的 Upload-Metadata 解析为媒体库内的目标绝对路径。
     * 先经 checkedName 校验 filename，再用扩展名白名单限制为受支持的音频/视频格式，最后交给
     * storage.destination 落到 folderId（缺省为空串即根，将因不可写被拒）指定的可写目录中。
     * @param metadata 由 metadata() 解析出的键值表，需含 filename，可含 folderId
     * @return 通过名称、扩展名与可写范围三重校验的绝对路径
     * @throws ResponseStatusException 名称非法或扩展名不受支持 400 / 目录越权 403/404
     * @throws IOException 路径解析失败
     */
    private Path target(Map<String, String> metadata) throws IOException {
        // filename 与新建目录共用 checkedName，保证上传与建目录的名字规则一致。
        String filename = StorageService.checkedName(metadata.get("filename"));
        // 扩展名白名单：只接受媒体库支持的音频/视频后缀，挡掉可执行文件与其它类型。
        if (!LibraryFiles.extensions().contains(LibraryFiles.extension(Path.of(filename)))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "此文件扩展名不受支持。请使用网页上传入口中列出的音频或视频格式。");
        }
        // folderId 缺省为空串 → 指向根，会在 destination 的 canWrite 处被拒绝。
        return storage.destination(metadata.getOrDefault("folderId", ""), filename);
    }

    /**
     * 懒加载并按暂存目录复用 tus 服务单例，synchronized 保证并发下只建一次。
     * 当可写范围被重新选定、stage 变化时重建服务（否则会继续往旧目录写分片）；重建时配置存储路径、
     * 端点、64 GiB 上限与 2 天过期，并立即 cleanup 清理过期上传。2 天过期为长期挂起的未完成上传
     * 兜底，避免几十 GiB 的半成品永久占用磁盘。
     * @param stage 当前上传暂存目录
     * @return 与 stage 绑定的 TusFileUploadService
     * @throws IOException 初始化或 cleanup 失败
     */
    private synchronized TusFileUploadService uploadService(Path stage) throws IOException {
        // stage 变化即废弃旧服务：可写范围切换后必须让分片写到新目录。
        if (service == null || !stage.equals(stagePath)) {
            service = new TusFileUploadService().withStoragePath(stage.toString())
                    .withUploadUri(ENDPOINT).withMaxUploadSize(MAX_BYTES)
                    .withUploadExpirationPeriod(Duration.ofDays(2).toMillis());
            // 重建时顺带清理超过 2 天的过期上传记录与分片。
            service.cleanup();
            stagePath = stage;
        }
        return service;
    }

    /**
     * 解析并校验 tus 的 Upload-Length 头。
     * @param value 十进制字节数字符串，可为 null
     * @return 合法长度（字节），范围 [1, 64 GiB]
     * @throws ResponseStatusException 非数字或空 400；≤0 或 >64 GiB 413
     */
    private static long length(String value) {
        try {
            long length = Long.parseLong(value);
            // 下限 1 字节、上限 MAX_BYTES(64 GiB)，与 tus 服务的 withMaxUploadSize 保持一致。
            if (length <= 0 || length > MAX_BYTES) {
                throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, "单文件支持 1 字节至 64 GiB。");
            }
            return length;
        } catch (NumberFormatException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "需要提供有效的文件长度。");
        }
    }

    /**
     * 解析 tus 的 Upload-Metadata 头为键值表。
     * 头格式为逗号分隔的「键 + 空格 + Base64(UTF-8 值)」；整体长度上限 4096 字符，防止超大头
     * 耗尽内存；值按 UTF-8 解码，头为空或 Base64 非法都以 400 拒绝。
     * @param value Upload-Metadata 原始头，可为 null
     * @return 解析出的键值表（无合法字段时为空表）
     * @throws ResponseStatusException 头缺失、超长或 Base64 非法 400
     */
    private static Map<String, String> metadata(String value) {
        // 4096 上限把不可信头挡在解析之前；null 也视为无效，避免空指针。
        if (value == null || value.length() > 4096) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上传信息无效。");
        }
        Map<String, String> result = new HashMap<>();
        try {
        // 每个字段按第一个空格分成键与 Base64 值，值以 UTF-8 解码。
            for (String field : value.split(",")) {
                String[] pair = field.strip().split(" ", 2);
                if (pair.length == 2) {
                    result.put(pair[0], new String(Base64.getDecoder().decode(pair[1]), StandardCharsets.UTF_8));
                }
            }
            return result;
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "上传信息无效。");
        }
    }

    /**
     * 统一的「同名文件」409 异常工厂。
     * @return 状态为 409 的 ResponseStatusException
     */
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "存在同名文件，请换一个名称再上传。");
    }
}
