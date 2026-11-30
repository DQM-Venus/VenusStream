package com.venus.stream.companion;

import android.net.Uri;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class ServerConnection {
    private static final long RESPONSE_LIMIT = 8L << 20;
    private static final Map<String, Map<String, Cookie>> SESSIONS = new ConcurrentHashMap<>();
    static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
            .cookieJar(new CookieJar() {
                @Override
                public void saveFromResponse(HttpUrl url, List<Cookie> cookies) {
                    Map<String, Cookie> session = SESSIONS.computeIfAbsent(origin(url), key -> new ConcurrentHashMap<>());
                    for (Cookie cookie : cookies) {
                        if (cookie.expiresAt() <= System.currentTimeMillis()) session.remove(cookie.name());
                        else session.put(cookie.name(), cookie);
                    }
                }

                @Override
                public List<Cookie> loadForRequest(HttpUrl url) {
                    Map<String, Cookie> session = SESSIONS.get(origin(url));
                    if (session == null) return Collections.emptyList();
                    java.util.ArrayList<Cookie> matching = new java.util.ArrayList<>();
                    for (Cookie cookie : session.values()) {
                        if (cookie.matches(url) && cookie.expiresAt() > System.currentTimeMillis()) matching.add(cookie);
                    }
                    return matching;
                }
            }).build();

    final HttpUrl base;

    ServerConnection(String value) {
        base = HttpUrl.parse(value);
        if (base == null || !base.username().isEmpty() || !base.password().isEmpty()
                || base.query() != null || base.fragment() != null || !"/".equals(base.encodedPath())
                || (!base.isHttps() && !privateAddress(base.host()))) {
            throw new IllegalArgumentException("请输入 VenusStream 的局域网 IPv4 地址或受信任的 HTTPS 地址。");
        }
    }

    private static String origin(HttpUrl address) {
        return address.scheme() + "://" + address.host() + ":" + address.port();
    }

    private static boolean privateAddress(String host) {
        String[] numbers = host.split("\\.", -1);
        if (numbers.length != 4) return false;
        int[] values = new int[4];
        for (int index = 0; index < 4; index++) {
            if (!numbers[index].matches("[0-9]{1,3}")) return false;
            values[index] = Integer.parseInt(numbers[index]);
            if (values[index] > 255) return false;
        }
        return values[0] == 10 || (values[0] == 192 && values[1] == 168)
                || (values[0] == 172 && values[1] >= 16 && values[1] <= 31);
    }

    JSONObject session() throws IOException, JSONException {
        return object("/api/auth/session");
    }

    void login(String username, String password) throws IOException, JSONException {
        JSONObject state = session();
        if (!state.optBoolean("configured")) throw new IOException("请先在电脑上创建 VenusStream 账户。");
        String csrf = state.getString("csrf");
        var form = new FormBody.Builder().add("username", username).add("password", password).build();
        var request = new Request.Builder().url(resolve("/api/auth/login")).post(form)
                .header("X-CSRF-TOKEN", csrf).build();
        try (var response = HTTP.newCall(request).execute()) {
            if (response.code() == 401) throw new IOException("用户名或密码不正确。");
            if (!response.isSuccessful()) throw new IOException("登录失败，服务器返回 " + response.code() + "。");
        }
    }

    JSONObject object(String path) throws IOException, JSONException {
        return new JSONObject(read(path));
    }

    JSONArray array(String path) throws IOException, JSONException {
        return new JSONArray(read(path));
    }

    String mediaUrl(String id) {
        return resolve("/api/media/" + id + "/stream").toString();
    }

    private HttpUrl resolve(String path) {
        var url = base.resolve(path);
        if (url == null || !origin(base).equals(origin(url))) throw new IllegalArgumentException("服务器地址无效。");
        return url;
    }

    private String read(String path) throws IOException {
        var request = new Request.Builder().url(resolve(path)).build();
        try (var response = HTTP.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("服务器返回 " + response.code() + "。");
            var body = response.body();
            if (body == null) throw new IOException("服务器返回了空内容。");
            var source = body.source();
            if (body.contentLength() > RESPONSE_LIMIT || source.request(RESPONSE_LIMIT + 1)) {
                throw new IOException("服务器返回的内容过大。");
            }
            return source.readUtf8();
        }
    }

    record Handoff(ServerConnection server, String id, long position, String caption) {
        static Handoff parse(Uri data) {
            if (!"venusstream".equals(data.getScheme()) || !"play".equals(data.getHost())) {
                throw new IllegalArgumentException("音频接力链接无效。");
            }
            String address = data.getQueryParameter("server");
            String id = data.getQueryParameter("id");
            if (address == null || id == null || !id.matches("[0-9a-fA-F\\-]{36}")) {
                throw new IllegalArgumentException("音频接力链接缺少所需内容。");
            }
            long offset = 0;
            String rawOffset = data.getQueryParameter("positionMs");
            if (rawOffset != null && rawOffset.matches("[0-9]{1,12}")) offset = Long.parseLong(rawOffset);
            String caption = data.getQueryParameter("caption");
            if (caption == null || !caption.matches("[a-zA-Z0-9_-]{1,128}")) caption = "";
            return new Handoff(new ServerConnection(address), id, offset, caption);
        }
    }
}
