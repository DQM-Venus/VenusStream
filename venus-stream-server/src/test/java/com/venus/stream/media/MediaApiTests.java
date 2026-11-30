package com.venus.stream.media;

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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MediaApiTests {

    private static final String SAMPLE_URL = "/api/media/sample/stream";
    private static final String SCAN_URL = "/api/library/scan";
    private static final byte[] SAMPLE = "ABCDEF".getBytes(StandardCharsets.US_ASCII);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
    private String csrf;

    @TempDir
    static Path temporary;

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper json;

    @MockitoBean
    MediaProbe probe;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("venus.media-root", () -> temporary.resolve("媒体").toString());
        registry.add("venus.data-dir", () -> temporary.resolve("数据").toString());
        registry.add("venus.sample-path", () -> "样片.mp4");
    }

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

    private HttpResponse<byte[]> write(String method, String path, String body) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .header("X-CSRF-TOKEN", csrf).method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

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

    private String readerId(String name) throws Exception {
        return read(request("GET", "/api/catalog?includeReadable=true&q=" + name, null)).path("items").path(0).path("id").asString();
    }

    private static void addReaderEntry(ZipOutputStream zip, String name, byte[] contents) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(contents);
        zip.closeEntry();
    }

    private static Path root() {
        return temporary.resolve("媒体");
    }

    private static Path sample() {
        return root().resolve("样片.mp4");
    }

    private void expectRange(String range, String contentRange, String bytes) throws Exception {
        var response = request("GET", SAMPLE_URL, range);
        assertThat(response.statusCode()).isEqualTo(206);
        assertThat(header(response, "Content-Range")).isEqualTo(contentRange);
        assertThat(header(response, "Content-Length")).isEqualTo(String.valueOf(bytes.length()));
        assertThat(response.body()).isEqualTo(bytes.getBytes(StandardCharsets.US_ASCII));
    }

    private String triggerScan() throws Exception {
        var response = request("POST", SCAN_URL, null);
        assertThat(response.statusCode()).isEqualTo(202);
        return read(response).path("id").asString();
    }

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

    private JsonNode read(HttpResponse<byte[]> response) {
        return json.readTree(response.body());
    }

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

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }
}
