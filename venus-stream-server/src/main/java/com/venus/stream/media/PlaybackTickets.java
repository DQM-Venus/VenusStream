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

/**
 * 为浏览器原生播放器签发短期播放票据，使无法附带认证头的 video/audio 请求也能播放原画流。
 * 【架构位置】被 MediaController.ticket 签发、被 MediaController.stream 经 allows 校验；对应 AppSecurity 中对媒体原画流 GET/HEAD 的 permitAll 放行。
 * 【协作】JdbcTemplate 持久化 playback_ticket 表；与 DeviceAccess 的 Bearer token 是两套独立凭证——票据面向匿名浏览器播放，token 面向 App 设备。
 * 【设计取舍】票据只以 SHA-256 摘要入库，有效期 12 小时，并与 media_id 绑定；明文票据只在签发的 URL 中出现一次。
 * 【约束】票据不做一次性消费，也不提供主动吊销；12 小时内对同一 media 可重复使用，失效只依赖 expires_at。
 * 【为什么这样设计】网页播放器的请求由浏览器自动发起、无法携带自定义头或 CSRF Token，故用带 ticket 的 URL 自证；哈希入库与 media_id 绑定把泄露影响限制在单个媒体与有限时间内。
 */
@Service
class PlaybackTickets {

    // 实例级 SecureRandom，用于生成 32 字节票据随机数；Service 单例持有一个即可。
    private final SecureRandom random = new SecureRandom();
    // playback_ticket 表的访问入口；token_hash 存摘要，media_id 与 expires_at 用于校验。
    private final JdbcTemplate jdbc;

    /**
     * 注入 JdbcTemplate。
     * @param jdbc 由 Spring 管理的数据库访问模板。
     */
    PlaybackTickets(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 为指定媒体签发一张播放票据，并返回可直接用于播放的 URL。
     * @param id 媒体 id；票据将与之绑定，调用方 MediaController.ticket 已先确认媒体存在且为需票据播放的格式。
     * @return Ticket，含带 ticket 查询参数的播放 URL 与绝对过期时间（epoch 毫秒）。
     * 失败/边界：不校验 id 是否存在（由上游负责）；系统时间影响过期计算；本方法每次都生成新票据，非幂等。
     * 12 小时有效期由 Duration.ofHours(12) 给出，兼顾一次观影时长与泄露窗口。
     */
    Ticket issue(String id) {
        long now = System.currentTimeMillis();
        // 有效期固定 12 小时：覆盖一次完整观看，又限制票据泄露后的可用时长。
        long expires = now + Duration.ofHours(12).toMillis();
        // 生成 32 字节随机数，Base64URL 无填充后恰为 43 字符，与 allows 的格式校验一致。
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        // 签发前惰性清理所有已过期票据；清理范围是全表而非仅当前 media，避免过期行长期堆积。
        jdbc.update("DELETE FROM playback_ticket WHERE expires_at<=?", now);
        // 只写入票据摘要、绑定的 media_id 与过期时间；明文票据不入库。
        jdbc.update("INSERT INTO playback_ticket (token_hash,media_id,expires_at) VALUES (?,?,?)",
                hash(token), id, expires);
        // 明文票据只出现在返回给前端的 URL 查询参数里，浏览器播放器据此自证。
        return new Ticket("/api/media/" + id + "/stream?ticket=" + token, expires);
    }

    /**
     * 校验票据是否允许播放指定媒体。
     * @param id 请求播放的媒体 id。
     * @param token URL 上的明文票据，可为 null。
     * @return 格式合法、摘要命中、media_id 一致且未过期时返回 true，否则 false。
     * 失败/边界：token 为 null 或不符合 43 字符格式直接返回 false（短路，省去查库）；查询无结果或返回 null 用 Boolean.TRUE.equals 兜底为 false。
     * 关键校验：SQL 同时比对 token_hash、media_id 与 expires_at 大于当前时间，保证票据不能跨媒体使用、过期即失效。
     */
    boolean allows(String id, String token) {
        // 先做格式校验；与签发端的 43 字符 Base64URL 一致，非法串不进入摘要与 SQL。
        // EXISTS 查询三重条件：票据摘要匹配、media_id 与当前请求一致、且未过期；任一不满足即拒绝。
        // 用 Boolean.TRUE.equals 包住 queryForObject，避免返回 null 时拆箱空指针。
        return token != null && token.matches("[A-Za-z0-9_-]{43}") && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM playback_ticket WHERE token_hash=? AND media_id=? AND expires_at>?)
                """, Boolean.class, hash(token), id, System.currentTimeMillis()));
    }

    /**
     * 计算票据的 SHA-256 十六进制摘要用于入库与比对。
     * @param token 明文票据。
     * @return 小写十六进制摘要。
     * 失败行为：SHA-256 不可用时抛 IllegalStateException（JDK 必带该算法，实际不会发生）。
     * 边界：按 US_ASCII 取字节，合法票据全为 ASCII。
     */
    private static String hash(String token) {
        try {
            // 票据只以摘要入库：库泄露不直接暴露可播放的 URL 参数。
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法生成播放凭据。", exception);
        }
    }

    /**
     * 签发票据的返回体：url 为含 ticket 查询参数的播放地址，expiresAt 为绝对过期时间（epoch 毫秒）。
     */
    record Ticket(String url, long expiresAt) {
    }
}
