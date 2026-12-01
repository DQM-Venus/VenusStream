package com.venus.stream.media;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import java.net.URI;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 媒体库 HTTP API 的端到端集成测试：以真实 Servlet 容器、真实 HTTP 客户端与真实 SQLite 验收
 * 流媒体 Range、目录/扫描、收藏与播放会话、音频队列、阅读器等一整条链路。
 *
 * <p>【验收层级】@SpringBootTest(RANDOM_PORT) 启动完整 Spring 应用，监听随机真实端口；用 JDK
 * HttpClient 发真实 HTTP 请求（含 Cookie 与 CSRF），后端连 @TempDir 下的真实 SQLite 文件库，
 * 因此是「真实 HTTP + 真实 SQLite」的集成测试，而非 mock MVC 或纯单元测试。
 *
 * <p>【测试替身与环境】@MockitoBean MediaProbe 替掉 ffprobe 外部进程：探测要么启动真实外部命令、
 * 要么需要真实媒体文件，集成测试里改为按用例返回可控元数据或抛 IOException，才能稳定验收扫描与
 * 发布逻辑；@DynamicPropertySource 把媒体根、数据目录、样片路径指向 @TempDir，隔离真实磁盘；
 * @LocalServerPort 注入随机端口，@TempDir 提供一次性目录。会话通过 /api/auth/setup + login 建立，
 * 由共享的 HTTP 客户端 CookieManager 维持登录态并保存 CSRF 令牌。
 *
 * <p>【为什么这样测】Range 偏移、目录权限、扫描作业状态、匿名票据、版本化进度等都横跨 Web 层、
 * 鉴权、文件系统与数据库，只有用真实端口与真实库串起来才能验准状态码、响应头与隔离语义；
 * 而 ffprobe 这类不可控外部依赖用 @MockitoBean 固定，兼顾真实性与可重复性。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MediaApiTests {

    // 样片流地址，多个 Range/下载用例共用；对应单文件示例模式下的 /api/media/sample/stream。
    private static final String SAMPLE_URL = "/api/media/sample/stream";
    // 扫描作业端点：POST 触发、GET 轮询状态，triggerScan/finishScan 都基于它。
    private static final String SCAN_URL = "/api/library/scan";
    // 6 字节 ASCII 样片内容：长度短且固定，便于精确断言 Content-Length/Range 与正文。
    private static final byte[] SAMPLE = "ABCDEF".getBytes(StandardCharsets.US_ASCII);
    // 带 CookieManager 的共享客户端：跨请求维持登录会话；连接超时 5 秒避免个别用例挂死。
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    // 当前会话的 CSRF 令牌，prepareSample 登录后刷新，所有写请求经 X-CSRF-TOKEN 携带。
    private String csrf;

    // 静态临时目录：媒体根、数据目录都在其下，@DynamicPropertySource 与 root()/sample() 共用。
    @TempDir
    static Path temporary;

    // 注入 RANDOM_PORT 的真实端口，所有请求都打到 127.0.0.1:port 上的真实容器。
    @LocalServerPort
    int port;

    // 注入应用自身的 Jackson ObjectMapper，用于 readTree 解析响应与构造请求体。
    @Autowired
    ObjectMapper json;

    // 用 Mockito 替身替换真实 MediaProbe：避免启动 ffprobe 外部进程/依赖真实媒体，
    // 使扫描与探测结果可控（when(probe.read(...)) 按用例返回元数据或抛 IOException）。
    @MockitoBean
    MediaProbe probe;

    /**
     * 在容器启动前把媒体根、数据目录、样片路径动态指向 @TempDir，实现磁盘隔离。
     * @param registry Spring 动态属性注册器
     */
    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("venus.media-root", () -> temporary.resolve("媒体").toString());
        registry.add("venus.data-dir", () -> temporary.resolve("数据").toString());
        registry.add("venus.sample-path", () -> "样片.mp4");
    }

    /**
     * 每个用例前置：创建媒体根并写入 6 字节样片，再确保处于已登录会话。
     * 读取 /api/auth/session 取 CSRF；若尚未 configured 则先 /api/auth/setup 建账户（验收 201），
     * 随后以表单登录（携带 CSRF，验收 204）并刷新 csrf。断言意图：后续所有请求都带有效登录态与
     * CSRF 令牌，使写端点不会被 401/403 干扰。
     * @throws Exception HTTP 或文件写入异常
     */
    @BeforeEach
    void prepareSample() throws Exception {
        Files.createDirectories(root());
        Files.write(sample(), SAMPLE);
        JsonNode session = read(request("GET", "/api/auth/session", null));
        csrf = session.path("csrf").asString();
        if (session.path("username").isNull()) {
            if (!session.path("configured").asBoolean()) {
                assertThat(write("POST", "/api/auth/setup", """
                        {"username":"验收","password":"测试密码仅用于验收123"}
                        """).statusCode()).isEqualTo(201);
            }
            var login = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
                    .header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString("username="
                            + java.net.URLEncoder.encode("验收", StandardCharsets.UTF_8) + "&password="
                            + java.net.URLEncoder.encode("测试密码仅用于验收123", StandardCharsets.UTF_8))).build();
            assertThat(HTTP.send(login, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(204);
            csrf = read(request("GET", "/api/auth/session", null)).path("csrf").asString();
        }
    }

    /**
     * 发送带 JSON 体与 CSRF 头的写请求（POST/PUT/DELETE 等），返回字节响应供状态码/JSON 断言。
     * @param method HTTP 方法
     * @param path 绝对路径
     * @param body JSON 请求体
     * @return 原始字节响应
     * @throws Exception HTTP 发送异常
     */
    private HttpResponse<byte[]> write(String method, String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", csrf).method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    /**
     * 验收 HEAD 与完整 GET 都基于原始样片文件，且文件消失后读数变为 404。
     * 前置：@BeforeEach 已写入 6 字节样片并登录。断言意图：HEAD 200 且带 Content-Length=6、
     * Content-Type=video/mp4、Accept-Ranges=bytes 且响应体为空；GET 200 返回完整 SAMPLE；
     * 删除样片后再 GET 返回 404，证明响应直接映射磁盘文件、未缓存陈旧内容。
     * @throws Exception HTTP 或文件异常
     */
    @Test
    void wholeResponseAndHeadUseTheOriginalFile() throws Exception {
        var head = request("HEAD", SAMPLE_URL, "bytes=1-2");
        assertThat(head.statusCode()).isEqualTo(200);
        assertThat(header(head, "Content-Length")).isEqualTo("6");
        assertThat(header(head, "Content-Type")).isEqualTo("video/mp4");
        assertThat(header(head, "Accept-Ranges")).isEqualTo("bytes");
        assertThat(head.body()).isEmpty();

        var whole = request("GET", SAMPLE_URL, null);
        assertThat(whole.statusCode()).isEqualTo(200);
        assertThat(header(whole, "Content-Length")).isEqualTo("6");
        assertThat(whole.body()).isEqualTo(SAMPLE);

        Files.delete(sample());
        assertThat(request("GET", SAMPLE_URL, null).statusCode()).isEqualTo(404);
    }

    /**
     * 验收单段/多段 Range 的精确偏移，以及非法区间统一返回 416。
     * 前置：6 字节样片已就绪。断言意图：bytes=1-2、3-、-2、5-100（越界上界被夹到文件尾）分别得到
     * 206 与正确的 Content-Range/正文；多段 0-0,4-5 返回 206 与 multipart/byteranges 且各段边界正确；
     * 6-（起点越界）、4-2（倒置）、invalid、-0 四类非法 Range 均返回 416，Content-Range 带
     * 未满足标记与总长 6、响应体为空——这组 416 边界专门锁定「不满足则整段拒绝」而非回退全量。
     * @throws Exception HTTP 异常
     */
    @Test
    void rangesHaveExactOffsetsAndRejectInvalidPositions() throws Exception {
        expectRange("bytes=1-2", "bytes 1-2/6", "BC");
        expectRange("bytes=3-", "bytes 3-5/6", "DEF");
        expectRange("bytes=-2", "bytes 4-5/6", "EF");
        expectRange("bytes=5-100", "bytes 5-5/6", "F");

        var multiple = request("GET", SAMPLE_URL, "bytes=0-0,4-5");
        assertThat(multiple.statusCode()).isEqualTo(206);
        assertThat(header(multiple, "Content-Type")).startsWith("multipart/byteranges");
        assertThat(new String(multiple.body(), StandardCharsets.US_ASCII))
                .contains("bytes 0-0/6", "bytes 4-5/6", "\r\nA\r\n", "\r\nEF\r\n");

        for (String invalid : List.of("bytes=6-", "bytes=4-2", "bytes=invalid", "bytes=-0")) {
            var response = request("GET", SAMPLE_URL, invalid);
            assertThat(response.statusCode()).isEqualTo(416);
            assertThat(header(response, "Content-Range")).isEqualTo("bytes */6");
            assertThat(response.body()).isEmpty();
        }
    }

    /**
     * 验收超过 4 GiB 的偏移仍能正确读取，锁定服务端用 long 而非 int 处理 Range 偏移。
     * 前置：删除样片后以 SPARSE 稀疏文件在 (2^32 + 51) 处写入 3 字节，避免为测试分配 4 GiB 实体数据。
     * 断言意图：GET bytes=offset- 返回 206，Content-Range 的起止与总长都按 long 计算，且正文恰为写入的
     * 3 字节；若偏移被截断为 int（32 位溢出）此用例必然失败，故它是大文件断点/拖动播放的关键回归。
     * @throws Exception 文件通道或 HTTP 异常
     */
    @Test
    void canReadAnOffsetBeyondFourGiB() throws Exception {
        long offset = (1L << 32) + 51;
        Files.delete(sample());
        try (SeekableByteChannel channel = Files.newByteChannel(sample(), StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, StandardOpenOption.SPARSE)) {
            channel.position(offset);
            channel.write(ByteBuffer.wrap(new byte[] {14, 25, 38}));
        }
        var response = request("GET", SAMPLE_URL, "bytes=" + offset + "-");
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(header(response, "Content-Range")).isEqualTo("bytes " + offset + "-" + (offset + 2) + "/" + (offset + 3));
        assertThat(response.body()).containsExactly((byte) 14, (byte) 25, (byte) 38);
    }

    /**
     * 验收扫描「单作业复用」与「遍历失败仍保留索引」，覆盖探测失败、文件缺失与整库不可遍历三种降级。
     * 前置：写入「秋色.mp4」与「损坏.mkv」两个样片文件，用 @MockitoBean MediaProbe 让正常文件探测
     * 阻塞在 CountDownLatch、损坏文件直接抛 IOException，从而可观察并发触发时的作业状态。
     * 断言意图：扫描运行中重复 triggerScan 返回同一个 job id（单作业、不重复起任务）；结束后 failures=1，
     * 「秋色」仍可检索且元数据/流可用、「损坏」标记 probeStatus=failed（失败不删除索引）；删除损坏文件
     * 再扫描 missing=1 但「秋色」id 不变；把整库临时移走使遍历失败时 state=failed，媒体详情仍 200 而
     * 流为 404（文件不可达但索引保留）。全程证明失败不会清空既有索引。
     * @throws Exception HTTP、文件或中断异常
     */
    @Test
    void scanReusesOneJobAndPreservesTheIndexAfterAFailedTraversal() throws Exception {
        Path film = root().resolve("秋色.mp4");
        Path broken = root().resolve("损坏.mkv");
        Files.write(film, SAMPLE);
        Files.write(broken, SAMPLE);
        CountDownLatch allowProbe = new CountDownLatch(1);
        when(probe.read(any())).thenAnswer(invocation -> {
            Path path = invocation.getArgument(0);
            if (path.equals(broken)) {
                throw new IOException("无法读取媒体参数。");
            }
            if (!allowProbe.await(10, TimeUnit.SECONDS)) {
                throw new IOException("等待探测超时。");
            }
            return new MediaMetadata("mp4", 1.0, "h264", "High", "yuv420p",
                    1920, 1080, 60.0, 1000000L, List.of(), List.of(), null, null, null, MediaMetadata.PROBE_REVISION);
        });

        try {
            String first = triggerScan();
            assertThat(triggerScan()).isEqualTo(first);
        } finally {
            allowProbe.countDown();
        }
        assertThat(finishScan().path("failures").asInt()).isEqualTo(1);
        JsonNode search = read(request("GET", "/api/media?q=%E7%A7%8B%E8%89%B2", null));
        assertThat(search.path("total").asInt()).isEqualTo(1);
        JsonNode item = search.path("items").path(0);
        String id = item.path("id").asString();
        assertThat(item.path("title").asString()).isEqualTo("秋色");
        assertThat(item.path("metadata").path("videoCodec").asString()).isEqualTo("h264");
        assertThat(read(request("GET", "/api/media?q=%E6%8D%9F%E5%9D%8F", null))
                .path("items").path(0).path("probeStatus").asString()).isEqualTo("failed");
        assertThat(request("GET", "/api/media/" + id + "/stream", null).body()).isEqualTo(SAMPLE);

        Files.delete(broken);
        triggerScan();
        assertThat(finishScan().path("missing").asInt()).isEqualTo(1);
        assertThat(read(request("GET", "/api/media/" + id, null)).path("id").asString()).isEqualTo(id);

        Path renamed = temporary.resolve("临时移开的目录");
        Files.move(root(), renamed);
        try {
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("failed");
            assertThat(request("GET", "/api/media/" + id, null).statusCode()).isEqualTo(200);
            assertThat(request("GET", "/api/media/" + id + "/stream", null).statusCode()).isEqualTo(404);
        } finally {
            Files.move(renamed, root());
        }
    }

    /**
     * 验收目录索引保留空文件夹、先排序后分页，以及「设为可写文件夹」前后建目录的权限变化。
     * 前置：建「剧集」及其子目录「分组」，写入第10集/第2集两个文件并扫描完成。
     * 断言意图：根下能列出「剧集」；按 size=1&page=1 分页时 total=3（含空文件夹）且首项是「第2集」
     * （先按名称排序再分页，而非按 id）；未设可写范围时在「剧集」下建目录返回 403，PUT 设为可写后
     * 返回 201、再次同名返回 409，呼应 StorageController 的仅本机/可写范围与同名冲突语义。
     * @throws Exception HTTP 或文件异常
     */
    @Test
    void catalogsPreserveEmptyFoldersAndSortBeforePagination() throws Exception {
        Path folder = Files.createDirectories(root().resolve("剧集"));
        Files.createDirectories(folder.resolve("分组"));
        Files.write(folder.resolve("第10集.mkv"), SAMPLE);
        Files.write(folder.resolve("第2集.mkv"), SAMPLE);
        triggerScan();
        assertThat(finishScan().path("state").asString()).isEqualTo("complete");
        JsonNode root = read(request("GET", "/api/folders/root", null));
        String id = root.path("items").path(0).path("id").asString();
        assertThat(root.path("items").path(0).path("title").asString()).isEqualTo("剧集");
        JsonNode page = read(request("GET", "/api/folders/" + id + "?size=1&page=1", null));
        assertThat(page.path("total").asInt()).isEqualTo(3);
        assertThat(page.path("items").path(0).path("title").asString()).isEqualTo("第2集");
        assertThat(page.path("breadcrumbs").path(1).path("name").asString()).isEqualTo("剧集");
        assertThat(write("POST", "/api/folders/" + id + "/children", "{\"name\":\"新目录\"}")
                .statusCode()).isEqualTo(403);
        assertThat(write("PUT", "/api/storage/scope", "{\"folderId\":\"" + id + "\"}")
                .statusCode()).isEqualTo(204);
        assertThat(write("POST", "/api/folders/" + id + "/children", "{\"name\":\"新目录\"}")
                .statusCode()).isEqualTo(201);
        assertThat(write("POST", "/api/folders/" + id + "/children", "{\"name\":\"新目录\"}")
                .statusCode()).isEqualTo(409);
    }

    /**
     * 验收下载、匿名播放票据与新旧播放会话各自独立的状态。
     * 前置：写入并扫描「同步验收.mp4」，取得媒体 id。
     * 断言意图：带 Range 的下载返回 206 且 Content-Disposition 含 attachment 与 filename*；未登录的
     * 匿名客户端直接访问 /stream 返回 401，而用 /ticket 签出的 URL 可 206 且可重复使用（匿名票据授权）；
     * 收藏 PUT 返回 204；创建 older/newer 两个播放会话后，用更大 seq 的 newer 覆盖、再用更小 seq 的
     * older 与过期 seq 的 newer 写入，最终状态仍为 positionMs=2100（按 seq 拒绝乱序/过期更新，
     * 新旧会话状态隔离），且收藏可见、历史 total≥2。
     * @throws Exception HTTP 异常
     */
    @Test
    void favoritesDownloadsAndNewerPlaybackSessionsKeepTheirOwnState() throws Exception {
        Path source = root().resolve("同步验收.mp4");
        Files.write(source, SAMPLE);
        triggerScan();
        finishScan();
        JsonNode item = read(request("GET", "/api/media?q=%E5%90%8C%E6%AD%A5%E9%AA%8C%E6%94%B6", null))
                .path("items").path(0);
        String id = item.path("id").asString();
        String api = "/api/media/" + id;
        String personal = "/api/me/media/" + id;
        var download = request("GET", api + "/download", "bytes=1-2");
        assertThat(download.statusCode()).isEqualTo(206);
        assertThat(header(download, "Content-Disposition")).contains("attachment", "filename*=");
        var downloadHead = request("HEAD", api + "/download", null);
        assertThat(downloadHead.statusCode()).isEqualTo(200);
        assertThat(header(downloadHead, "ETag")).isNotBlank().isEqualTo(header(download, "ETag"));
        assertThat(header(download, "Content-Range")).isEqualTo("bytes 1-2/6");
        assertThat(new String(download.body(), StandardCharsets.UTF_8)).isEqualTo("BC");

        var anonymous = HttpClient.newHttpClient();
        var publicStream = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + api + "/stream")).build();
        assertThat(anonymous.send(publicStream, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
        String signed = read(request("POST", api + "/ticket", null)).path("url").asString();
        var authorizedRange = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + signed))
                .header("Range", "bytes=0-0").build();
        assertThat(anonymous.send(authorizedRange, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(206);
        assertThat(anonymous.send(authorizedRange, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(206);

        assertThat(write("PUT", "/api/me/favorites/" + id, "{}").statusCode()).isEqualTo(204);
        String older = read(request("POST", personal + "/playback", null)).path("id").asString();
        String newer = read(request("POST", personal + "/playback", null)).path("id").asString();
        write("PUT", "/api/me/playback/" + newer, "{\"seq\":2,\"positionMs\":2100,\"durationMs\":5000,\"ended\":false}");
        write("PUT", "/api/me/playback/" + older, "{\"seq\":9,\"positionMs\":1700,\"durationMs\":5000,\"ended\":false}");
        write("PUT", "/api/me/playback/" + newer, "{\"seq\":1,\"positionMs\":500,\"durationMs\":5000,\"ended\":false}");
        JsonNode state = read(request("GET", personal, null));
        assertThat(state.path("positionMs").asInt()).isEqualTo(2100);
        assertThat(state.path("favorite").asBoolean()).isTrue();
        assertThat(read(request("GET", "/api/me/history", null)).path("total").asInt()).isGreaterThanOrEqualTo(2);
    }

    /**
     * 验收新增音频格式进入同一播放队列并保持各自媒体类型、字幕与 nextId 串联。
     * 前置：写入 FLAC/m4a/aac/ogg/oga/opus 六个音频样片及一个首曲的 WEBVTT 字幕，扫描完成。
     * 断言意图：目录检索出 6 条且 kind 均为 audio；每条按扩展名返回正确的 Content-Type、Range 字节正确；
     * /audio 上下文里除末条外 nextId 指向列表下一条（同一队列顺序）；首曲的 captions 可读出「验收字幕」。
     * @throws Exception HTTP 或文件异常
     */
    @Test
    void addedAudioFormatsAppearInTheSameQueueAndKeepTheirMediaType() throws Exception {
        var extensions = List.of("FLAC", "m4a", "aac", "ogg", "oga", "opus");
        var types = List.of("audio/flac", "audio/mp4", "audio/aac", "audio/ogg", "audio/ogg", "audio/ogg");
        var tracks = new java.util.ArrayList<Path>();
        Path subtitle = root().resolve("格式验收1.FLAC.vtt");
        try {
            for (int i = 0; i < extensions.size(); i++) {
                Path path = root().resolve("格式验收" + (i + 1) + "." + extensions.get(i));
                Files.write(path, SAMPLE);
                tracks.add(path);
            }
            Files.writeString(subtitle, "WEBVTT\n\n00:01.000 --> 00:02.000\n验收字幕\n");
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            String query = java.net.URLEncoder.encode("格式验收", StandardCharsets.UTF_8);
            JsonNode list = read(request("GET", "/api/catalog?q=" + query, null)).path("items");
            assertThat(list.size()).isEqualTo(extensions.size());
            for (int i = 0; i < list.size(); i++) {
                JsonNode item = list.path(i);
                assertThat(item.path("kind").asString()).isEqualTo("audio");
                String id = item.path("id").asString();
                String path = "/api/media/" + id;
                var stream = request("GET", path + "/stream", "bytes=1-2");
                assertThat(stream.statusCode()).isEqualTo(206);
                assertThat(header(stream, "Content-Type")).isEqualTo(types.get(i));
                assertThat(stream.body()).containsExactly((byte) 'B', (byte) 'C');
                JsonNode context = read(request("GET", path + "/audio", null));
                if (i + 1 < list.size()) {
                    assertThat(context.path("nextId").asString()).isEqualTo(list.path(i + 1).path("id").asString());
                }
                if (i == 0) {
                    JsonNode queue = read(request("GET", path + "/queue", null));
                    assertThat(queue.size()).isEqualTo(extensions.size());
                    for (int track = 0; track < list.size(); track++) {
                        assertThat(queue.path(track).path("id").asString()).isEqualTo(list.path(track).path("id").asString());
                    }
                    String track = context.path("captions").path(0).path("id").asString();
                    assertThat(read(request("GET", path + "/captions/" + track, null))
                            .path(0).path("text").asString()).isEqualTo("验收字幕");
                }
            }
        } finally {
            Files.deleteIfExists(subtitle);
            for (Path track : tracks) Files.deleteIfExists(track);
        }
    }

    /**
     * 验收阅读器需显式开启、漫画/归档/纯文本模式、损坏归档拒绝与版本化阅读进度。
     * 前置：生成 PNG、纯文本（GB18030）、漫画 CBZ、混合 zip、含 ../ 越权条目的坏 CBZ 并扫描完成。
     * 断言意图：默认目录不含可读项（需 includeReadable=true 才纳入）；漫画 manifest mode=comic、页按
     * 1/2/10 自然序、页面字节与缩略图正确；混合 zip 为 archive；坏归档因路径穿越返回 422；阅读进度用
     * manifest.revision 保存成功(204)、用过期 revision 再写返回 409（乐观锁版本化）；收藏漫画仅在
     * includeReadable=true 时出现；纯文本按 offset/limit 分块返回 GB18030 与「继续阅读」、查询命中偏移正确，
     * 且个人阅读列表同时含文本与漫画两条独立进度。
     * @throws Exception HTTP、图像或文件异常
     */
    @Test
    void readersOptInAndKeepSeparateVersionedProgress() throws Exception {
        Path comic = root().resolve("reader-comic.cbz");
        Path mixed = root().resolve("reader-mixed.zip");
        Path text = root().resolve("reader-text.txt");
        Path bad = root().resolve("reader-bad.cbz");
        Path picture = root().resolve("reader-picture.png");
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB), "png", output);
        byte[] image = output.toByteArray();
        try {
            Files.write(picture, image);
            Files.writeString(text, "第一章\r\n继续阅读这里", java.nio.charset.Charset.forName("GB18030"));
            try (var zip = new ZipOutputStream(Files.newOutputStream(comic))) {
                addReaderEntry(zip, "1/10.png", image);
                addReaderEntry(zip, "1/2.png", image);
                addReaderEntry(zip, "1/1.png", image);
            }
            try (var zip = new ZipOutputStream(Files.newOutputStream(mixed))) {
                addReaderEntry(zip, "插画/1.png", image);
                addReaderEntry(zip, "音频/1.flac", SAMPLE);
            }
            try (var zip = new ZipOutputStream(Files.newOutputStream(bad))) {
                addReaderEntry(zip, "../1.png", image);
            }
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            assertThat(read(request("GET", "/api/catalog?q=reader-", null)).path("total").asInt()).isZero();
            String comicId = readerId("reader-comic");
            String rootUrl = "/api/reader/" + comicId;
            JsonNode manifest = read(request("GET", rootUrl, null));
            assertThat(manifest.path("mode").asString()).isEqualTo("comic");
            JsonNode pages = manifest.path("entries");
            assertThat(List.of(pages.path(0).path("name").asString(), pages.path(1).path("name").asString(),
                    pages.path(2).path("name").asString())).containsExactly("1.png", "2.png", "10.png");
            String page = pages.path(1).path("id").asString();
            assertThat(request("GET", rootUrl + "/pages/" + page, null).body()).isEqualTo(image);
            assertThat(header(request("GET", rootUrl + "/thumbnail", null), "Content-Type")).isEqualTo("image/jpeg");
            assertThat(read(request("GET", "/api/reader/" + readerId("reader-mixed"), null)).path("mode").asString())
                    .isEqualTo("archive");
            assertThat(request("GET", "/api/reader/" + readerId("reader-bad"), null).statusCode()).isEqualTo(422);

            String progress = "/api/me/reading/" + comicId;
            var saved = json.createObjectNode().put("revision", manifest.path("revision").asString()).put("pageId", page);
            assertThat(write("PUT", progress, saved.toString()).statusCode()).isEqualTo(204);
            assertThat(read(request("GET", progress, null)).path("pageId").asString()).isEqualTo(page);
            assertThat(write("PUT", progress, saved.put("revision", "已过期").toString()).statusCode()).isEqualTo(409);
            assertThat(write("PUT", "/api/me/favorites/" + comicId, "{}").statusCode()).isEqualTo(204);
            assertThat(read(request("GET", "/api/me/favorites?includeReadable=true", null)).path("items").toString())
                    .contains(comicId);
            assertThat(read(request("GET", "/api/me/favorites", null)).path("items").toString()).doesNotContain(comicId);
            String textId = readerId("reader-text");
            String textUrl = "/api/reader/" + textId + "/text";
            JsonNode chunk = read(request("GET", textUrl + "?offset=4&limit=4", null));
            assertThat(chunk.path("encoding").asString()).isEqualTo("GB18030");
            assertThat(chunk.path("text").asString()).isEqualTo("继续阅读");
            assertThat(read(request("GET", textUrl + "?query=%E9%98%85%E8%AF%BB", null)).path("matchOffset").asInt())
                    .isEqualTo(6);
            String revision = read(request("GET", "/api/reader/" + textId, null)).path("revision").asString();
            assertThat(write("PUT", "/api/me/reading/" + textId, json.createObjectNode().put("revision", revision)
                    .put("offset", 4).put("encoding", "GB18030").toString()).statusCode()).isEqualTo(204);
            assertThat(read(request("GET", "/api/me/reading", null)).path("items").toString()).contains(textId, comicId);
        } finally {
            for (Path path : List.of(comic, mixed, text, bad, picture)) Files.deleteIfExists(path);
        }
    }

    @Test
    void favoritesFilterBeforePagingAndRefreshArchiveClassification() throws Exception {
        Path folder = Files.createDirectories(root().resolve("shelf-categories"));
        Path comic = folder.resolve("shelf-comic.zip");
        Path mixed = folder.resolve("shelf-mixed.zip");
        Path video = folder.resolve("shelf-video.mp4");
        Path audio = folder.resolve("shelf-audio.flac");
        var paths = new java.util.ArrayList<>(List.of(comic, mixed, video, audio));
        var favoriteIds = new java.util.ArrayList<String>();
        var picture = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(30, 46, BufferedImage.TYPE_INT_RGB), "png", picture);
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(comic))) {
                addReaderEntry(zip, "1.png", picture.toByteArray());
            }
            try (var zip = new ZipOutputStream(Files.newOutputStream(mixed))) {
                addReaderEntry(zip, "1.png", picture.toByteArray());
                addReaderEntry(zip, "1.flac", SAMPLE);
            }
            Files.write(video, SAMPLE);
            Files.write(audio, SAMPLE);
            for (int i = 0; i < 36; i++) {
                Path novel = folder.resolve("shelf-novel-" + i + ".txt");
                paths.add(novel);
                Files.writeString(novel, "小说验收样例");
            }
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            var catalog = read(request("GET", "/api/catalog?includeReadable=true&q=shelf-&size=100", null));
            var ids = new java.util.HashMap<String, String>();
            for (JsonNode item : catalog.path("items")) ids.put(item.path("title").asString(), item.path("id").asString());
            assertThat(ids).hasSize(paths.size());
            String base = "/api/me/favorites";
            for (Path path : paths) {
                String id = ids.get(path.getFileName().toString().replaceFirst("\\.[^.]+$", ""));
                assertThat(write("PUT", base + "/" + id, "{}").statusCode()).isEqualTo(204);
                favoriteIds.add(id);
            }
            String comicId = ids.get("shelf-comic");
            String mixedId = ids.get("shelf-mixed");
            assertThat(read(request("GET", base + "?includeReadable=true&size=36", null)).path("items").toString())
                    .doesNotContain(comicId);
            var comics = awaitFavoriteClassification(base + "?category=comic&size=36");
            assertThat(comics.path("items").toString()).contains(comicId).doesNotContain(mixedId);
            assertThat(read(request("GET", base + "?category=novel&size=3", null)).path("total").asInt()).isEqualTo(36);
            assertThat(read(request("GET", base + "?category=video", null)).path("items").toString())
                    .contains(ids.get("shelf-video")).doesNotContain(ids.get("shelf-audio"));
            assertThat(read(request("GET", base + "?category=audio", null)).path("items").toString())
                    .contains(ids.get("shelf-audio")).doesNotContain(ids.get("shelf-video"));
            assertThat(request("GET", base + "?category=unknown", null).statusCode()).isEqualTo(400);

            try (var zip = new ZipOutputStream(Files.newOutputStream(mixed))) {
                addReaderEntry(zip, "漫画页.png", picture.toByteArray());
            }
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            assertThat(awaitFavoriteClassification(base + "?category=comic").path("items").toString()).contains(mixedId);
            assertThat(write("DELETE", base + "/" + comicId, "").statusCode()).isEqualTo(204);
            assertThat(awaitFavoriteClassification(base + "?category=comic").path("items").toString()).doesNotContain(comicId);
        } finally {
            for (String id : favoriteIds) write("DELETE", "/api/me/favorites/" + id, "");
            for (Path path : paths) Files.deleteIfExists(path);
            Files.deleteIfExists(folder);
        }
    }

    private JsonNode awaitFavoriteClassification(String url) throws Exception {
        for (int attempt = 0; attempt < 80; attempt++) {
            var response = request("GET", url, null);
            assertThat(response.statusCode()).isEqualTo(200);
            JsonNode shelf = read(response);
            if (!shelf.path("classificationPending").asBoolean()) return shelf;
            Thread.sleep(30);
        }
        throw new AssertionError("收藏漫画包未完成识别。");
    }

    @Test
    void opensEpubComicInSpineOrderAndKeepsItsProgress() throws Exception {
        Path comic = root().resolve("reader-epub-comic.epub");
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(48, 64, BufferedImage.TYPE_INT_RGB), "png", output);
        byte[] pageBytes = output.toByteArray();
        output.reset();
        ImageIO.write(new BufferedImage(70, 50, BufferedImage.TYPE_INT_RGB), "png", output);
        byte[] coverBytes = output.toByteArray();

        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(comic))) {
                addReaderEntry(zip, "mimetype", "application/epub+zip".getBytes(StandardCharsets.UTF_8));
                addReaderEntry(zip, "META-INF/container.xml", """
                        <container xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                          <rootfiles><rootfile full-path="OPS/%E6%BC%AB%E7%94%BB.opf"/></rootfiles>
                        </container>
                        """.getBytes(StandardCharsets.UTF_8));
                addReaderEntry(zip, "OPS/漫画.opf", """
                        <package xmlns="http://www.idpf.org/2007/opf">
                          <manifest>
                            <item id="second" href="pages/p1.svg" media-type="image/svg+xml"/>
                            <item id="first" href="pages/p9.xhtml" media-type="application/xhtml+xml"/>
                            <item id="repeat" href="images/1.png" media-type="image/png"/>
                            <item id="cover" href="images/art.png" media-type="image/png" properties="cover-image"/>
                          </manifest>
                          <spine><itemref idref="first"/><itemref idref="second"/>
                            <itemref idref="repeat"/><itemref idref="cover" linear="no"/>
                          </spine>
                        </package>
                        """.getBytes(StandardCharsets.UTF_8));
                addReaderEntry(zip, "OPS/pages/p9.xhtml", """
                        <!DOCTYPE html SYSTEM "file:///venus-unavailable-test.dtd">
                        <html xmlns="http://www.w3.org/1999/xhtml"><body>
                          <img src="../images/%E7%AC%AC%209.png"/>
                          <img src="file:///not-a-comic-page.png"/>
                        </body></html>
                        """.getBytes(StandardCharsets.UTF_8));
                addReaderEntry(zip, "OPS/pages/p1.svg", """
                        <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
                          <image xlink:href="../images/1.png"/>
                        </svg>
                        """.getBytes(StandardCharsets.UTF_8));
                addReaderEntry(zip, "OPS/images/1.png", pageBytes);
                addReaderEntry(zip, "OPS/images/第 9.png", pageBytes);
                addReaderEntry(zip, "OPS/images/art.png", coverBytes);
                addReaderEntry(zip, "OPS/images/未使用.png", pageBytes);
            }

            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            String id = readerId("reader-epub-comic");
            String url = "/api/reader/" + id;
            JsonNode manifest = read(request("GET", url, null));
            assertThat(manifest.path("format").asString()).isEqualTo("epub");
            assertThat(manifest.path("mode").asString()).isEqualTo("comic");
            var entries = manifest.path("entries");
            assertThat(entries.size()).isEqualTo(3);
            assertThat(List.of(entries.path(0).path("name").asString(), entries.path(1).path("name").asString(),
                    entries.path(2).path("name").asString())).containsExactly("第 9.png", "1.png", "1.png");
            String last = entries.path(2).path("id").asString();
            assertThat(last).isNotEqualTo(entries.path(1).path("id").asString());
            assertThat(request("GET", url + "/pages/" + last, null).body()).isEqualTo(pageBytes);

            var thumbnail = request("GET", url + "/thumbnail", null);
            assertThat(header(thumbnail, "Content-Type")).isEqualTo("image/jpeg");
            assertThat(ImageIO.read(new ByteArrayInputStream(thumbnail.body())).getWidth()).isEqualTo(70);
            var download = request("GET", url + "/download", null);
            assertThat(download.statusCode()).isEqualTo(200);
            assertThat(header(download, "Content-Disposition")).contains("attachment", "reader-epub-comic.epub");
            assertThat(download.body()).isEqualTo(Files.readAllBytes(comic));

            String progress = "/api/me/reading/" + id;
            var saved = json.createObjectNode().put("revision", manifest.path("revision").asString()).put("pageId", last);
            assertThat(write("PUT", progress, saved.toString()).statusCode()).isEqualTo(204);
            assertThat(read(request("GET", progress, null)).path("pageId").asString()).isEqualTo(last);
            String favorite = "/api/me/favorites/" + id;
            assertThat(write("PUT", favorite, "{}").statusCode()).isEqualTo(204);
            try {
                var comics = awaitFavoriteClassification("/api/me/favorites?category=comic");
                assertThat(comics.path("items").toString()).contains(id);
            } finally {
                write("DELETE", favorite, "");
            }
        } finally {
            Files.deleteIfExists(comic);
        }
    }

    /**
     * 验收超大图片与漫画页返回原始字节、缩略图对超大图返回 422。
     * 前置：生成 1200×55000 的二值 PNG（像素面积极大），分别作为独立图片与 CBZ 内页写入并扫描完成。
     * 断言意图：/image 与 /pages/{id} 都返回与写入完全一致的原始字节（不重编码、不缩放）；独立图片的
     * /thumbnail 因超出缩略图尺寸上限返回 422，证明超大图拒绝生成缩略图但仍可原样取用。
     * @throws Exception HTTP、图像或文件异常
     */
    @Test
    void returnsOriginalBytesForOversizedImagesAndComicPages() throws Exception {
        Path picture = root().resolve("reader-large-image.png");
        Path comic = root().resolve("reader-large-comic.cbz");
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(1200, 55_000, BufferedImage.TYPE_BYTE_BINARY), "png", output);
        byte[] image = output.toByteArray();
        try {
            Files.write(picture, image);
            try (var zip = new ZipOutputStream(Files.newOutputStream(comic))) {
                addReaderEntry(zip, "1.png", image);
            }
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            String pictureUrl = "/api/reader/" + readerId("reader-large-image");
            var original = request("GET", pictureUrl + "/image", null);
            assertThat(original.statusCode()).isEqualTo(200);
            assertThat(original.body()).isEqualTo(image);
            assertThat(request("GET", pictureUrl + "/thumbnail", null).statusCode()).isEqualTo(422);

            String comicUrl = "/api/reader/" + readerId("reader-large-comic");
            JsonNode manifest = read(request("GET", comicUrl, null));
            String pageId = manifest.path("entries").path(0).path("id").asString();
            var comicPage = request("GET", comicUrl + "/pages/" + pageId, null);
            assertThat(comicPage.statusCode()).isEqualTo(200);
            assertThat(comicPage.body()).isEqualTo(image);
        } finally {
            Files.deleteIfExists(comic);
            Files.deleteIfExists(picture);
        }
    }

    /**
     * 验收应用锁定画质配置时，兼容播放会话按请求返回 HDR 或经济画质。
     * 前置：用 @MockitoBean 让指定影片探测返回 Main10/yuv420p10le/smpte2084 的 HEVC 4K 元数据，
     * 写入样片并扫描完成。断言意图：对 keepQuality=true/false 两种输入，创建兼容会话均返回 202，
     * 会话 quality 分别为 compatible 与 economy（未保留画质时回落经济档），并在 finally 中 DELETE 会话清理。
     * @throws Exception HTTP 或文件异常
     */
    @Test
    void servesTheRequestedHdrQualityWhenTheAppLocksTheProfile() throws Exception {
        Path film = root().resolve("manual-quality-hdr.mp4");
        var metadata = new MediaMetadata("mp4", 10.0, "hevc", "Main 10", "yuv420p10le",
                3840, 2160, 60.0, 18_000_000L, List.of(), List.of(),
                null, null, "smpte2084", MediaMetadata.PROBE_REVISION);
        when(probe.read(film)).thenReturn(metadata);
        Files.write(film, SAMPLE);
        try {
            triggerScan();
            assertThat(finishScan().path("state").asString()).isEqualTo("complete");
            String path = "/api/media/" + readerId("manual-quality-hdr") + "/compatible";
            for (boolean keepQuality : List.of(true, false)) {
                var input = json.createObjectNode().put("quality", "compatible").put("positionMs", 0)
                        .put("copyVideo", false);
                if (keepQuality) input.put("keepQuality", true);
                var response = write("POST", path, input.toString());
                assertThat(response.statusCode()).as("%s", new String(response.body(), StandardCharsets.UTF_8)).isEqualTo(202);
                JsonNode session = read(response);
                try {
                    assertThat(session.path("quality").asString())
                            .isEqualTo(keepQuality ? "compatible" : "economy");
                } finally {
                    write("DELETE", path + "/" + session.path("id").asString(), "{}");
                }
            }
        } finally {
            Files.deleteIfExists(film);
        }
    }

    /**
     * 以 includeReadable=true 检索指定名称的可读项并取首个 id，供各阅读器用例定位资源。
     * @param name 文件名关键字
     * @return 匹配到的媒体 id
     * @throws Exception HTTP 异常
     */
    private String readerId(String name) throws Exception {
        return read(request("GET", "/api/catalog?includeReadable=true&q=" + name, null)).path("items").path(0).path("id").asString();
    }

    /**
     * 向 ZipOutputStream 写入一个条目（名 + 内容），用于构造漫画/混合/损坏归档样本。
     * @param zip 目标 zip 输出流
     * @param name 条目名（可含 ../ 以构造越权坏样本）
     * @param contents 条目字节
     * @throws IOException 写入失败
     */
    private static void addReaderEntry(ZipOutputStream zip, String name, byte[] contents) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(contents);
        zip.closeEntry();
    }

    /**
     * @return @TempDir 下的媒体库根路径，与 @DynamicPropertySource 的 venus.media-root 一致
     */
    private static Path root() {
        return temporary.resolve("媒体");
    }

    /**
     * @return 根目录下的样片文件路径「样片.mp4」，对应示例模式映射的 sample 资源
     */
    private static Path sample() {
        return root().resolve("样片.mp4");
    }

    /**
     * 断言单段 Range 的状态码、Content-Range、Content-Length 与正文精确匹配。
     * @param range Range 头取值
     * @param contentRange 期望的 Content-Range
     * @param bytes 期望正文（ASCII）
     * @throws Exception HTTP 异常
     */
    private void expectRange(String range, String contentRange, String bytes) throws Exception {
        var response = request("GET", SAMPLE_URL, range);
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(header(response, "Content-Range")).isEqualTo(contentRange);
        assertThat(header(response, "Content-Length")).isEqualTo(String.valueOf(bytes.length()));
        assertThat(response.body()).isEqualTo(bytes.getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * POST 触发一次扫描并断言 202，返回作业 id 用于验证单作业复用。
     * @return 本次/当前扫描作业 id
     * @throws Exception HTTP 异常
     */
    private String triggerScan() throws Exception {
        var response = request("POST", SCAN_URL, null);
        assertThat(response.statusCode()).isEqualTo(202);
        return read(response).path("id").asString();
    }

    /**
     * 轮询 GET 扫描状态直到不再 running（最多 100 次、每次间隔 35ms），返回终态 JSON。
     * @return 扫描终态（含 state/failures/missing 等计数）
     * @throws Exception HTTP 异常；超时未完成抛 AssertionError
     */
    private JsonNode finishScan() throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            var status = read(request("GET", SCAN_URL, null));
            if (!status.path("state").asString().equals("running")) {
                return status;
            }
            Thread.sleep(35);
        }
        throw new AssertionError("扫描任务未在规定时间内完成。");
    }

    /**
     * 把字节响应体解析为 Jackson JsonNode。
     * @param response HTTP 字节响应
     * @return 解析后的 JSON 树
     */
    private JsonNode read(HttpResponse<byte[]> response) {
        return json.readTree(response.body());
    }

    /**
     * 通用请求构造器：拼接真实端口 URL、设置 10 秒超时；range 非空则加 Range 头，POST 额外带
     * Content-Type 与 CSRF 头并发送空 JSON 体，其余方法发送空体。
     * @param method HTTP 方法
     * @param path 绝对路径
     * @param range Range 头取值，可为 null
     * @return 字节响应
     * @throws Exception HTTP 发送异常
     */
    private HttpResponse<byte[]> request(String method, String path, String range) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (range != null) {
            builder.header("Range", range);
        }
        if (method.equals("POST")) {
            builder.header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf)
                    .POST(HttpRequest.BodyPublishers.ofString("{}"));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    /**
     * 取响应首个指定头值，缺失则抛异常（迫使测试显式断言关键响应头存在）。
     * @param response HTTP 响应
     * @param name 头名
     * @return 首个头值
     */
    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }
}
