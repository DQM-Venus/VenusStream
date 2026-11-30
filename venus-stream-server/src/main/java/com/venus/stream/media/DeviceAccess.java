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

/**
 * 管理安卓设备的配对码与 Bearer token，是 App 无状态认证的设备凭证中心。
 * 【架构位置】供 DeviceController 颁发配对码/二维码与列出设备，供 AppSecurity.DeviceFilter 在每次请求校验 token；两者共用同一份 app_device 表。
 * 【协作】JdbcTemplate 持久化设备与 token 摘要；AppTls 提供二维码里的证书指纹（不在本类）；AppSecurity 把校验通过的 Identity 写入安全上下文。
 * 【设计取舍】配对码短期有效且一次性、有并发上限；token 只以 SHA-256 摘要入库，明文仅在颁发时返回一次；内存中的 pending 表只存摘要与过期时间，不落库。
 * 【并发】offer 与 pair 用 synchronized 串行化，保证 pending 的清理、计数与消费是原子的；authenticate/list/revoke 只访问数据库，不加锁。
 * 【无状态要求】服务本身不持有 token 明文，认证完全依赖数据库摘要比对，可多实例共享同一库。
 * 【为什么这样设计】摘要入库使数据库泄露不直接暴露可用 token；一次性配对码配合仅本机生成二维码，把设备准入收敛到物理接触服务端电脑的人。
 */
@Service
final class DeviceAccess {
    // 配对码有效期，单位毫秒，300000 即 5 分钟；取 5 分钟是让管理员有足够时间扫码，又尽量缩短一次性码的暴露窗口。
    private static final long WINDOW_MS = 300_000;
    // 进程级 SecureRandom，用于生成 32 字节随机码或 token；共享实例避免频繁播种，且密码学强度足以抵抗猜测。
    private static final SecureRandom RANDOM = new SecureRandom();
    // 内存中的待配对表：键为配对码的 SHA-256 摘要，值为绝对过期时间（epoch 毫秒）。不存明文码，也不落库；由 offer/pair 的 synchronized 保护。
    private final Map<String, Long> pending = new HashMap<>();
    // 设备表 app_device 的访问入口；token 以摘要形式存入 token_hash 列。
    private final JdbcTemplate jdbc;

    /**
     * 注入 JdbcTemplate。
     * @param jdbc 由 Spring 管理的数据库访问模板。
     */
    DeviceAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 在服务端本机生成一个一次性配对码，供二维码携带。
     * @return Pairing，含明文配对码与绝对过期时间（epoch 毫秒）。
     * 失败行为：未完成配对数达到 32 上限时抛 429 TOO_MANY_REQUESTS。
     * 边界：每次先清理已过期条目再计数，过期码不占用配额；返回的明文码只在此刻出现一次，内存仅保存其摘要。
     * 并发：synchronized 保证清理、上限检查与写入是原子的。
     */
    synchronized Pairing offer() {
        long now = System.currentTimeMillis();
        // 先剔除过期项，避免失效配对长期占用并发配额。
        pending.values().removeIf(expiry -> expiry <= now);
        // 并发上限 32：限制同一时刻未完成配对的数量，抑制批量猜测或刷码；达到上限返回 429。
        if (pending.size() >= 32) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "未完成的配对过多，请稍后重试。");
        }
        // 生成 32 字节随机码（Base64URL 后为 43 字符），格式约束见 validToken。
        String code = randomToken();
        // 过期时间 = 当前时间 + 5 分钟窗口。
        long expires = now + WINDOW_MS;
        // pending 只存摘要不存明文；二维码里带的是明文，校验时用同样摘要查找。
        pending.put(digest(code), expires);
        return new Pairing(code, expires);
    }

    /**
     * 用一次性配对码换取设备 Bearer token，并把设备登记入库。
     * @param code 二维码中的明文配对码，须符合 43 字符格式。
     * @param name 设备名称，可空；会去除控制字符并截断。
     * @return DeviceToken，含设备 id 与明文 token（仅此一次返回）。
     * 失败行为：格式不符、已过期、已使用或不存在的码抛 401。
     * 边界：成功后立即从 pending 移除，实现一次性；设备名清洗后为空则回退为默认值，最长 80 字符。
     * 并发：synchronized 与 offer 互斥，保证同一码不会被两个请求同时消费成功。
     */
    synchronized DeviceToken pair(String code, String name) {
        // 先验格式，避免无效串进入摘要与查表。
        if (!validToken(code)) throw invalidPairing();
        String key = digest(code);
        // 用配对码摘要查 pending；pending 里从不保存明文。
        Long expires = pending.get(key);
        long now = System.currentTimeMillis();
        // 不存在或已过期都按无效配对处理，并顺手清理该键。
        if (expires == null || expires <= now) {
            pending.remove(key);
            throw invalidPairing();
        }
        // 设备 id 用随机 UUID，避免可枚举。
        String id = UUID.randomUUID().toString();
        // 设备名去掉控制字符并 strip；为空回退默认值，最长截到 80 字符，防止异常输入入库。
        String label = name == null ? "" : name.replaceAll("[\\p{Cntrl}]", "").strip();
        if (label.isEmpty()) label = "安卓设备";
        if (label.length() > 80) label = label.substring(0, 80);
        // 生成 32 字节随机 token。
        String token = randomToken();
        // 只把 token 的 SHA-256 摘要写入 token_hash 列；明文 token 不落库。
        jdbc.update("INSERT INTO app_device(id,name,token_hash,created_at) VALUES (?,?,?,?)",
                id, label, digest(token), now);
        // 消费成功即移除配对码，保证一次性，防止同一码重复换 token。
        pending.remove(key);
        // 明文 token 仅随本次响应返回给 App，之后服务端不再保存。
        return new DeviceToken(id, token);
    }

    /**
     * 校验 Bearer token 并返回对应设备身份。
     * @param token App 请求携带的明文 token，须符合 43 字符格式。
     * @return 命中 token_hash 则返回 Identity（实现 Principal）；格式不符、不存在或已吊销返回 Optional.empty()。
     * 失败/边界：只按摘要精确匹配，不做时间判断（设备无过期，靠 revoke 吊销）；每次请求都查库，无缓存。
     * 该方法不加 synchronized：只读数据库，且 pending 不参与，可由多个请求并发调用。
     */
    Optional<Identity> authenticate(String token) {
        // 先做格式校验，格式不符直接拒绝，省去一次查库。
        if (!validToken(token)) return Optional.empty();
        // 以 token 摘要查询 app_device；库里没有明文 token 可比。
        return jdbc.query("SELECT id FROM app_device WHERE token_hash=?",
                (row, index) -> new Identity(row.getString(1)), digest(token)).stream().findFirst();
    }

    /**
     * 列出已配对设备，供本机管理界面展示。
     * @return 按 created_at 倒序的 Device 列表（id、name、createdAt），不含任何 token 或摘要。
     * 边界：无分页，设备数量由配对上限与人工吊销控制。
     */
    List<Device> list() {
        return jdbc.query("SELECT id,name,created_at FROM app_device ORDER BY created_at DESC",
                (row, index) -> new Device(row.getString(1), row.getString(2), row.getLong(3)));
    }

    /**
     * 删除指定设备，使其 token 立即失效。
     * @param id 设备 UUID。
     * @return 无。
     * 失败/边界：id 不存在时影响 0 行且静默返回，重复调用结果一致（幂等）；删除后该设备后续 authenticate 返回 empty。
     */
    void revoke(String id) {
        jdbc.update("DELETE FROM app_device WHERE id=?", id);
    }

    /**
     * 生成密码学随机的 token 或配对码。
     * @return 32 字节随机数经 Base64URL 无填充编码后的 43 字符字符串。
     * 边界：字符集恰为 validToken 允许的范围，且 32 字节提供 256 位熵。
     */
    static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 校验 token 或配对码格式。
     * @param token 待校验字符串，可为 null。
     * @return 非 null 且恰为 43 个 Base64URL 字符（A-Za-z0-9_-）时返回 true。
     * 边界：长度或字符集不符返回 false，避免异常输入进入摘要计算与 SQL。
     */
    private static boolean validToken(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }

    /**
     * 计算 token 或配对码的 SHA-256 十六进制摘要，用于入库与比对。
     * @param token 明文字符串。
     * @return 小写十六进制 SHA-256。
     * 失败行为：SHA-256 不可用时抛 IllegalStateException（JDK 必带该算法，实际不会发生）。
     * 边界：按 US_ASCII 取字节，因合法 token 全为 ASCII，与 UTF-8 结果一致。
     */
    private static String digest(String token) {
        try {
            // 只存摘要：数据库泄露也不会直接暴露可用的 Bearer token 或配对码。
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("无法校验设备凭证。", exception);
        }
    }

    /**
     * 构造配对失败的统一 401 异常。
     * @return 带配对已过期或已使用提示的 ResponseStatusException。
     * 边界：过期、已消费、格式不符共用同一提示，不区分具体原因以免泄露配对码状态。
     */
    private static ResponseStatusException invalidPairing() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "配对已过期或已使用，请在电脑上重新生成。");
    }

    // 配对二维码载荷：code 为一次性明文码，expiresAt 为绝对过期时间（epoch 毫秒）。
    record Pairing(String code, long expiresAt) {}
    // 管理列表用的设备视图：id、名称、创建时间；刻意不含 token_hash。
    record Device(String id, String name, long createdAt) {}
    // 配对成功返回：设备 id 与仅此一次下发的明文 token。
    record DeviceToken(String deviceId, String token) {}
    // 认证成功后写入 SecurityContext 的设备身份，实现 Principal 以适配 Controller 的 Principal 参数。
    record Identity(String id) implements Principal {
        /**
         * 返回带 device: 前缀的稳定名称。
         * @return device: 加设备 id。
         * 边界：该名称会被 CompatiblePlaybackController 等当作 owner 键使用，与网页账户名处于不同命名空间。
         */
        @Override
        public String getName() {
            return "device:" + id;
        }
    }
}
