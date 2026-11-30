package com.venus.stream.media;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import static java.nio.charset.StandardCharsets.US_ASCII;

@Service
class PlaybackTickets {

    private final SecureRandom random = new SecureRandom();
    private final JdbcTemplate jdbc;

    PlaybackTickets(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Ticket issue(String id) {
        long now = System.currentTimeMillis();
        long expires = now + Duration.ofHours(12).toMillis();
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("DELETE FROM playback_ticket WHERE expires_at<=?", now);
        jdbc.update("INSERT INTO playback_ticket (token_hash,media_id,expires_at) VALUES (?,?,?)",
                hash(token), id, expires);
        return new Ticket("/api/media/" + id + "/stream?ticket=" + token, expires);
    }

    boolean allows(String id, String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}") && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM playback_ticket WHERE token_hash=? AND media_id=? AND expires_at>?)
                """, Boolean.class, hash(token), id, System.currentTimeMillis()));
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法生成播放凭据。", exception);
        }
    }

    record Ticket(String url, long expiresAt) {
    }
}
