package com.venus.stream.media;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
final class DeviceAccess {
    private static final long WINDOW_MS = 300_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Map<String, Long> pending = new HashMap<>();
    private final JdbcTemplate jdbc;

    DeviceAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    synchronized Pairing offer() {
        long now = System.currentTimeMillis();
        pending.values().removeIf(expiry -> expiry <= now);
        if (pending.size() >= 32) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "未完成的配对过多，请稍后重试。");
        }
        String code = randomToken();
        long expires = now + WINDOW_MS;
        pending.put(digest(code), expires);
        return new Pairing(code, expires);
    }

    synchronized DeviceToken pair(String code, String name) {
        if (!validToken(code)) throw invalidPairing();
        String key = digest(code);
        Long expires = pending.get(key);
        long now = System.currentTimeMillis();
        if (expires == null || expires <= now) {
            pending.remove(key);
            throw invalidPairing();
        }
        String id = UUID.randomUUID().toString();
        String label = name == null ? "" : name.replaceAll("[\\p{Cntrl}]", "").strip();
        if (label.isEmpty()) label = "安卓设备";
        if (label.length() > 80) label = label.substring(0, 80);
        String token = randomToken();
        jdbc.update("INSERT INTO app_device(id,name,token_hash,created_at) VALUES (?,?,?,?)",
                id, label, digest(token), now);
        pending.remove(key);
        return new DeviceToken(id, token);
    }

    Optional<Identity> authenticate(String token) {
        if (!validToken(token)) return Optional.empty();
        return jdbc.query("SELECT id FROM app_device WHERE token_hash=?",
                (row, index) -> new Identity(row.getString(1)), digest(token)).stream().findFirst();
    }

    List<Device> list() {
        return jdbc.query("SELECT id,name,created_at FROM app_device ORDER BY created_at DESC",
                (row, index) -> new Device(row.getString(1), row.getString(2), row.getLong(3)));
    }

    void revoke(String id) {
        jdbc.update("DELETE FROM app_device WHERE id=?", id);
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean validToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法校验设备凭证。", exception);
        }
    }

    private static ResponseStatusException invalidPairing() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "配对已过期或已使用，请在电脑上重新生成。");
    }

    record Pairing(String code, long expiresAt) {}
    record Device(String id, String name, long createdAt) {}
    record DeviceToken(String deviceId, String token) {}
    record Identity(String id) implements Principal {
        @Override
        public String getName() {
            return "device:" + id;
        }
    }
}
