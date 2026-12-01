package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import java.util.Optional;

import com.venus.stream.VenusProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 媒体库服务端的 HTTP 入口：为网页与安卓 App 提供统一的 /api 媒体浏览、原画播放与下载能力。
 * 处于架构的控制器层，向下依赖 MediaIndex（检索与元数据）、LibraryFiles（磁盘文件解析）、
 * LibraryScan（扫描任务）、PlaybackTickets（匿名播放票据）、VideoSubtitles（内嵌字幕）
 * 与 FolderIndex（目录面包屑）；自身不持有媒体数据，仅做鉴权、参数校验与 HTTP 语义编排。
 * 设计取舍：原画与下载共用 transfer，以 download 标志区分——播放仅放行 audio/video 并以真实 MIME 响应，
 * 下载强制 application/octet-stream 并附 UTF-8 编码的中文文件名；两者均声明 Accept-Ranges: bytes
 * 以支撑 HTTP Range 断点续传，并由 FileSystemResource 配合 Spring 产出 206，天然使用 64 位偏移避免大于 4GiB 溢出。
 * 鉴权：播放端点允许持有效 ticket 的匿名访问（供页面音视频标签直接取流），其余端点依赖登录主体；
 * 并发：扫描任务由 LibraryScan 单例复用，控制器对动态响应一律 CacheControl.noStore，避免跨会话缓存越权。
 * 所有文件解析异常统一收敛为 404，既不泄漏磁盘路径，也不把私有库结构暴露给未授权调用方。
 */
@RestController
@RequestMapping("/api")
class MediaController {

    /** 应用配置，用于 sample 模式的示例路径与 ffmpeg 等参数读取。 */
    private final VenusProperties properties;
    /** 媒体索引，负责关键词检索、按 id 查询、目录内列表与稳定排序。 */
    private final MediaIndex index;
    /** 磁盘文件解析，把相对路径映射为可读的 MediaFile（路径、大小、MIME）。 */
    private final LibraryFiles files;
    /** 全库扫描任务，单实例复用，start() 反映当前是否已在扫描。 */
    private final LibraryScan scan;
    /** 匿名播放票据，校验 ticket 是否允许在未登录下访问指定媒体。 */
    private final PlaybackTickets tickets;
    /** 内嵌字幕抽取，按 window 分窗返回时间轴 cue 列表。 */
    private final VideoSubtitles videoSubtitles;
    /** 目录索引，提供父目录面包屑与相对路径换算。 */
    private final FolderIndex folders;

    /**
     * 由 Spring 构造注入全部协作者；控制器无状态，字段均为 final 且构造后不变。
     *
     * @param properties 应用配置，读取 sample 模式与示例路径
     * @param index 媒体索引，提供检索与元数据查询
     * @param files 磁盘文件解析器，负责把相对路径解析为 MediaFile
     * @param scan 扫描任务单例，供状态查询与触发复用
     * @param tickets 匿名播放票据，供流端点放行校验
     * @param videoSubtitles 内嵌字幕抽取服务
     * @param folders 目录索引，供面包屑与父目录换算
     */
    MediaController(VenusProperties properties, MediaIndex index, LibraryFiles files, LibraryScan scan,
                    PlaybackTickets tickets, VideoSubtitles videoSubtitles, FolderIndex folders) {
        this.properties = properties;
        this.index = index;
        this.files = files;
        this.scan = scan;
        this.tickets = tickets;
        this.videoSubtitles = videoSubtitles;
        this.folders = folders;
    }

    /**
     * 关键词检索媒体列表，供网页与 App 首页分页浏览。
     * HTTP：GET /api/media，成功返回 200，响应体为 MediaIndex.MediaPage。
     * 鉴权：依赖登录主体，无额外放行条件；幂等：纯读操作，相同参数结果一致。
     *
     * @param q 关键词，缺省为空串；先 strip 去除首尾空白，空串表示不过滤
     * @param page 页码，从 0 开始，必须大于等于 0
     * @param size 每页条数，取值 1 到 100，缺省 24
     * @return 命中媒体的分页结果；排序由 MediaIndex 保证稳定，避免翻页时条目重复或漂移
     * @throws ResponseStatusException 当 page 小于 0 或 size 不在 1 到 100 时返回 400
     */
    @GetMapping("/media")
    MediaIndex.MediaPage list(@RequestParam(defaultValue = "") String q,
                              @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "24") int size) {
        // 分页边界在入口处兜底：负页码或超大 size 会触发索引层全表扫描，size 上限 100 防止单次响应过大；
        // 校验先于检索，保证越界参数不会污染排序与缓存。
        if (page < 0 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "分页参数超出允许范围。");
        }
        return index.search(q.strip(), page, size);
    }

    /**
     * 按 id 查询单个媒体详情。
     * HTTP：GET /api/media/{id}，命中返回 200 与媒体对象；未命中返回 404。
     * 鉴权：依赖登录主体；幂等：纯读，幂等。
     *
     * @param id 媒体唯一标识
     * @return 对应的媒体条目
     * @throws ResponseStatusException 找不到该 id 时返回 404
     */
    @GetMapping("/media/{id}")
    MediaItem detail(@PathVariable String id) {
        return index.find(id).orElseThrow(MediaController::notFound);
    }

    /**
     * 返回某个视频在同目录下的上一个与下一个媒体，供播放器连续播放切换。
     * HTTP：GET /api/media/{id}/neighbors，成功返回 200；响应显式 noStore，避免邻居关系被共享缓存。
     * 鉴权：依赖登录主体；幂等：纯读，幂等。仅对 video 类型生效，非视频返回 404。
     *
     * @param id 当前视频的媒体 id
     * @return 面包屑、前驱与后继；位于首或尾时对应侧为 null
     * @throws ResponseStatusException 媒体不存在、非视频、找不到父目录或在兄弟列表中定位失败时返回 404
     */
    @GetMapping("/media/{id}/neighbors")
    ResponseEntity<Neighbors> neighbors(@PathVariable String id) {
        var item = index.find(id).filter(media -> "video".equals(media.kind())).orElseThrow(MediaController::notFound);
        String parent = FolderIndex.parentOf(index.findPath(item.id()).orElseThrow(MediaController::notFound));
        // 依赖 MediaIndex.inFolder 返回的自然排序（文件名或路径序）列表，线性定位当前项再取左右邻居；
        // 这样前后翻页顺序与库浏览器一致，避免按入库时间抖动，第二个参数 false 表示不递归子目录。
        var siblings = index.inFolder(parent, false);
        int position = 0;
        while (position < siblings.size() && !siblings.get(position).id().equals(id)) position++;
        if (position == siblings.size()) throw notFound();
        var folder = folders.findPath(parent).map(row -> new FolderIndex.Crumb(row.id(), row.name())).orElse(null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Neighbors(folder,
                position > 0 ? siblings.get(position - 1) : null,
                position + 1 < siblings.size() ? siblings.get(position + 1) : null));
    }

    /** 邻居响应体：folder 为所属目录面包屑，previous 与 next 为同目录自然排序下的前驱与后继，缺省为 null。 */
    record Neighbors(FolderIndex.Crumb folder, MediaIndex.AudioReference previous, MediaIndex.AudioReference next) {
    }

    /** 供播放器一次取得同目录、同类型的自然排序队列。 */
    @GetMapping("/media/{id}/queue")
    ResponseEntity<List<MediaIndex.AudioReference>> queue(@PathVariable String id) {
        var item = index.find(id).filter(media -> "video".equals(media.kind()) || "audio".equals(media.kind()))
                .orElseThrow(MediaController::notFound);
        String parent = FolderIndex.parentOf(index.findPath(id).orElseThrow(MediaController::notFound));
        var siblings = index.inFolder(parent, "audio".equals(item.kind()));
        if (siblings.stream().noneMatch(media -> media.id().equals(id))) throw notFound();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(siblings);
    }

    /**
     * 按分窗返回视频内嵌字幕的时间轴，供播放器边下边显，避免一次性加载整轨字幕。
     * HTTP：GET /api/media/{id}/video-subtitles/{stream}，成功返回 200；noStore 防止字幕被代理缓存。
     * 鉴权：依赖登录主体；幂等：纯读，幂等。仅对 video 类型生效。
     *
     * @param id 视频媒体 id
     * @param stream 内嵌字幕流序号，直接透传给字幕解析层
     * @param window 分窗序号，从 0 开始，缺省 0；按窗口切片返回 cue，越界由解析层返回空列表
     * @return 该窗口内的字幕 cue 列表
     * @throws ResponseStatusException 媒体不存在或非视频时返回 404；文件不可读时由 resolve 统一转 404
     */
    @GetMapping("/media/{id}/video-subtitles/{stream}")
    ResponseEntity<List<CaptionParser.Cue>> videoSubtitle(@PathVariable String id, @PathVariable int stream,
                                                         @RequestParam(defaultValue = "0") int window) {
        var item = index.find(id).filter(media -> "video".equals(media.kind())).orElseThrow(MediaController::notFound);
        // window 由 VideoSubtitles 自行分窗（按时间轴切片），控制器不校验上界，超大窗口返回空列表而非报错；
        // 这样播放器预取下一窗时不会因越界失败，也避免把整轨字幕一次灌入响应。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(videoSubtitles.cues(item, resolve(id), stream, window));
    }

    /**
     * 原画与音频流端点，网页与 App 的音视频标签通过此地址取流，支持 HTTP Range 断点续传。
     * HTTP：GET 或 HEAD /api/media/{id}/stream，带有效 Range 时由 Spring 返回 206，完整请求返回 200，
     * 非法 Range 返回 416；HEAD 仅回响应头不传正文。
     * 放行与鉴权：已登录主体直接放行；未登录时仅当 ticket 通过 PlaybackTickets.allows 校验才放行，
     * 否则返回 401——票据用于让无法携带认证头的媒体标签在短时间内匿名取流。
     * 幂等：GET 与 HEAD 为纯读幂等；Range 不改变资源本身。
     *
     * @param id 媒体 id
     * @param range 可选的 Range 请求头（bytes 形式），可为 null 表示请求完整内容
     * @param ticket 匿名播放票据，仅未登录时参与校验
     * @param principal 登录主体，为 null 表示匿名
     * @param request 原始请求，用于判定 HEAD 与读取方法
     * @return 原画响应；206、200、416 由 transfer 依 Range 与请求方法决定
     * @throws ResponseStatusException 匿名且票据无效时返回 401；媒体不可读或类型不符时返回 404
     */
    @RequestMapping(path = "/media/{id}/stream", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> stream(@PathVariable String id,
                             @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                             @RequestParam(required = false) String ticket, Principal principal,
                             HttpServletRequest request) {
        // 匿名访问的唯一放行口子：仅当票据与该 id 匹配才允许，避免票据被跨媒体复用导致越权播放；
        // 已登录请求直接跳过票据校验，票据只服务于无法带认证头的标签取流场景。
        if (principal == null && !tickets.allows(id, ticket)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请登录或重新获取播放地址。");
        }
        return transfer(id, range, request, false);
    }

    /**
     * 为指定媒体签发匿名播放票据，供页面音视频标签在无认证头时取流。
     * HTTP：POST /api/media/{id}/ticket，成功返回 200 与票据；响应 noStore 避免票据被缓存泄漏。
     * 鉴权：依赖登录主体（只有已登录用户才被允许为媒体签发匿名票据）；幂等：非幂等，每次调用签发新票据。
     *
     * @param id 媒体 id
     * @return 新签发的票据及其有效期
     * @throws ResponseStatusException 媒体不存在，或该格式被判定为可直接读取（无需票据）时返回 404
     */
    @PostMapping("/media/{id}/ticket")
    ResponseEntity<PlaybackTickets.Ticket> ticket(@PathVariable String id) {
        index.find(id).filter(item -> !LibraryFiles.readable(item.format())).orElseThrow(MediaController::notFound);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(tickets.issue(id));
    }

    /**
     * 媒体下载端点，与 stream 共用 transfer 但强制以附件形式下载。
     * HTTP：GET 或 HEAD /api/media/{id}/download，成功 200，带 Range 时 206，非法 Range 416；
     * 响应 Content-Type 为 application/octet-stream 且带 Content-Disposition 附件头。
     * 鉴权：未显式校验票据，依赖上层登录主体；幂等：GET 与 HEAD 为纯读幂等。
     *
     * @param id 媒体 id
     * @param range 可选 Range 请求头
     * @param request 原始请求，用于判定 HEAD
     * @return 下载响应；文件名以 UTF-8 编码，中文名不会乱码
     * @throws ResponseStatusException 媒体不可读时返回 404
     */
    @RequestMapping(path = "/media/{id}/download", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> download(@PathVariable String id,
                               @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                               HttpServletRequest request) {
        return transfer(id, range, request, true);
    }

    /**
     * 阅读器（可读文档与图片类格式）专用下载端点。
     * HTTP：GET 或 HEAD /api/reader/{id}/download，成功 200，带 Range 时 206，非法 Range 416。
     * 鉴权：依赖登录主体；幂等：GET 与 HEAD 为纯读幂等。仅放行 LibraryFiles.readable 判定的可读格式。
     *
     * @param id 媒体 id
     * @param range 可选 Range 请求头
     * @param request 原始请求，用于判定 HEAD
     * @return 附件下载响应
     * @throws ResponseStatusException 媒体不存在或格式不属于可读类型时返回 404
     */
    @RequestMapping(path = "/reader/{id}/download", method = {RequestMethod.GET, RequestMethod.HEAD})
    ResponseEntity<?> readerDownload(@PathVariable String id,
                                      @RequestHeader(name = HttpHeaders.RANGE, required = false) String range,
                                      HttpServletRequest request) {
        index.find(id).filter(item -> LibraryFiles.readable(item.format())).orElseThrow(MediaController::notFound);
        return transfer(id, range, request, true);
    }

    /**
     * 原画传输的公共实现：被 stream、download、readerDownload 复用，是 Range、206、416 与下载语义的唯一收口。
     * 设计取舍：download 为 true 时放宽类型校验（任意格式可下载）并强制八进制流与附件头；为 false 即播放时
     * 仅放行 audio/video 且保留真实 MIME，避免把任意文件当流媒体推给播放器。
     * 所有动态响应 noStore，防止私有媒体字节被中间代理或共享缓存留存。
     *
     * @param id 媒体 id
     * @param range 原始 Range 请求头，可能为 null 或非法字符串
     * @param request 原始请求，用于判定 HEAD
     * @param download 是否为下载语义，影响 MIME、Content-Disposition 与类型放行
     * @return 200 完整内容、206 局部内容（由 Spring 依据 Range 生成）、416 非法范围或 HEAD 的纯头响应
     * @throws ResponseStatusException 播放端类型不符或文件不可读时由 resolve 与 notFound 抛出 404
     */
    private ResponseEntity<?> transfer(String id, String range, HttpServletRequest request, boolean download) {
        LibraryFiles.MediaFile file = resolve(id);
        // 播放路径只允许音视频：防止可读文档与图片被当作流媒体标签源，降低内容嗅探与越权探测面。
        if (!download && !file.mimeType().startsWith("video/") && !file.mimeType().startsWith("audio/")) throw notFound();
        MediaType type = MediaType.parseMediaType(file.mimeType());
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.noStore());
        // 声明 bytes 单位的范围支持，客户端据此发起断点续传与拖动进度条；FileSystemResource 底层用 long 偏移，
        // 能表达超过 4GiB 的位置，避免 int 溢出把大文件尾部截断成错误区间。
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.setContentType(download ? MediaType.APPLICATION_OCTET_STREAM : type);
        // 下载把真实 MIME 收敛为八进制流并附附件头；文件名显式按 UTF-8 编码，保证中文名在各浏览器不乱码、
        // 也不会被浏览器当作可内联执行的媒体打开。
        if (download) {
            headers.setContentDisposition(ContentDisposition.attachment()
                    .filename(file.path().getFileName().toString(), StandardCharsets.UTF_8).build());
            try {
                var modified = java.nio.file.Files.getLastModifiedTime(file.path());
                headers.setETag("\"" + id + "-" + file.size() + "-" +
                        modified.to(java.util.concurrent.TimeUnit.NANOSECONDS) + "\"");
            } catch (java.io.IOException exception) {
                throw notFound();
            }
        }
        // HEAD 只回状态与头（含 Content-Length），不打开也不传输文件体，供播放器探测长度与是否支持 Range。
        if (request.getMethod().equals("HEAD")) {
            return ResponseEntity.ok().headers(headers).contentLength(file.size()).build();
        }

        // FileSystemResource 配合 ResponseEntity 交给 Spring 的 ResourceHttpMessageConverter：存在合法 Range 时
        // 自动切片并返回 206 与 Content-Range；偏移量按 long 计算，天然支持大于 4GiB 文件。
        FileSystemResource resource = new FileSystemResource(file.path());
        // 先手工解析并校验 Range：若等 Spring 渲染 body 时才解析，非法范围会抛异常变成 500；
        // 这里提前把语法错误、空范围、越界范围统一转成规范的 416，避免错误语义外泄。
        if (range != null) {
            try {
                List<HttpRange> ranges = HttpRange.parseRanges(range);
                if (ranges.isEmpty()) {
                    throw new IllegalArgumentException("字节范围为空。");
                }
                // 用真实资源长度预校验每个范围是否越界；toResourceRegions 内部按 long 计算偏移，防止 4GiB 溢出。
                HttpRange.toResourceRegions(ranges, resource);
            } catch (IllegalArgumentException exception) {
                // 416 必须带 Content-Range，其值为 bytes 加星号斜杠再加资源完整长度（RFC 7233），
                // 用于告知客户端真实大小而非可用区间；同时保留 Accept-Ranges 并把 Content-Length 置 0 表示无实体。
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + file.size())
                        .contentLength(0).build();
            }
        }
        // 无 Range 或范围合法：由 Spring 在写出 FileSystemResource 时识别 Range 头并生成 206 分片，否则为 200 全量。
        return ResponseEntity.ok().headers(headers).body(resource);
    }

    /**
     * 查询当前库扫描任务状态，供 startScan 之后轮询进度。
     * HTTP：GET /api/library/scan，返回 200 与当前 ScanStatus；无副作用。
     * 鉴权：依赖登录主体；幂等：纯读幂等。
     *
     * @return 扫描单例的当前状态（空闲、运行中或未配置等）
     */
    @GetMapping("/library/scan")
    LibraryScan.ScanStatus scanStatus() {
        return scan.current();
    }

    /**
     * 列出服务端支持的媒体扩展名，供前端筛选与扫描前校验。
     * HTTP：GET /api/library/formats，返回 200 与扩展名列表；无副作用。
     * 鉴权：依赖登录主体；幂等：纯读幂等，结果由 LibraryFiles 静态定义。
     *
     * @return 受支持的扩展名字符串列表
     */
    @GetMapping("/library/formats")
    java.util.List<String> formats() {
        return LibraryFiles.extensions();
    }

    /**
     * 触发一次全库扫描；LibraryScan 内部单任务复用，重复调用不会叠加并行扫描。
     * HTTP：POST /api/library/scan，已接受返回 202 并带当前状态，根目录未配置返回 409 并带状态；
     * 不返回 200，因为扫描是异步任务，完成与否需另查 scanStatus。
     * 鉴权：依赖登录主体；幂等：非严格幂等，重复提交复用同一在跑任务而非新建。
     *
     * @return 扫描状态；202 表示任务已受理或运行中，409 表示尚未配置媒体根目录
     */
    @PostMapping(path = "/library/scan", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LibraryScan.ScanStatus> startScan() {
        LibraryScan.ScanStatus status = scan.start();
        // unconfigured 表示未设置媒体库根目录，无法启动扫描，用 409 Conflict 明确表达"当前状态不允许该操作"，
        // 而非 400（参数没错）或 500（非服务端故障）。
        if (status.state().equals("unconfigured")) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(status);
        }
        // 其余情况一律 202 Accepted：告知客户端请求已被接受但尚未完成，可轮询 /api/library/scan 获取进度；
        // 单任务复用保证多次点击只对应同一个后台扫描，不会并发重写索引。
        return ResponseEntity.accepted().body(status);
    }

    /**
     * 把媒体 id 解析为可读磁盘文件；sample 模式下 id 为 sample 时改用配置的示例路径。
     * 意图：把索引缺失、文件不存在、路径非法与 IO 失败全部收敛为 404，避免把磁盘路径、
     * 文件是否存在等细节泄漏给客户端，也防止借异常差异遍历探测私有库。
     *
     * @param id 媒体 id，或 sample 模式下的特殊值 sample
     * @return 已确认可读的 MediaFile
     * @throws ResponseStatusException 任一步失败（含 IOException 与 InvalidPathException）均返回 404
     */
    private LibraryFiles.MediaFile resolve(String id) {
        Optional<String> relative = properties.sampleMode() && id.equals("sample")
                ? Optional.of(properties.samplePath())
                : index.findPath(id);
        if (relative.isEmpty()) {
            throw notFound();
        }
        // files.find 可能因磁盘 IO 失败抛 IOException，或 id 拼出非法路径抛 InvalidPathException；
        // 二者与索引未命中对客户端都等价于资源不可读，故在 catch 中统一转 404，
        // 不把异常类型或磁盘结构泄漏出去，也避免演变成 500。
        try {
            return files.find(relative.get()).orElseThrow(MediaController::notFound);
        } catch (IOException | InvalidPathException exception) {
            throw notFound();
        }
    }

    /** 构造统一的 404 响应：文案刻意不区分媒体不存在与文件不可读，防止据错误信息探测私有库内容。 */
    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到媒体或文件不可读。");
    }
}
