package com.venus.stream.media;

import java.nio.charset.StandardCharsets;
import java.security.Principal;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 提供网页端的会话探测与首次开户两个 /api/auth 端点。
 * 【架构位置】面向 8090 的 SPA：/api/auth/session 在 permitAll 白名单中，供前端启动即查询状态；/api/auth/setup 同样匿名可用，但内部强制仅本机，是创建唯一所有者账户的入口。
 * 【协作】OwnerStore 存取单账户；PasswordEncoder（BCrypt）编码密码；AppSecurity.local 判定是否本机；CSRF Token 由过滤链生成后从请求属性取出下发给前端。
 * 【设计取舍】开户不走表单登录，而是独立的 REST 端点并要求本机发起，避免公网匿名创建账户；会话探测一次返回 configured、username、local 与 csrf，让 SPA 拿到渲染所需的全部状态。
 * 【约束】两者都不依赖已认证身份（session 允许 principal 为 null）；csrf 字段依赖 CsrfTokenRequestAttributeHandler 已把 token 放入请求属性。
 * 【为什么这样设计】把是否已开户、是否本机、CSRF Token 合并为一个 no-store 响应，减少前端探测请求，也避免在未开户状态下暴露需要认证的端点。
 */
@RestController
class OwnerController {

    // 单账户存储，用于查询 configured 与创建账户。
    private final OwnerStore owners;
    // BCrypt 编码器，仅用于开户时把明文密码转成哈希；登录校验由 Spring Security 使用同一个 Bean 完成。
    private final PasswordEncoder passwords;

    /**
     * 注入账户存储与密码编码器。
     * @param owners 单账户存储。
     * @param passwords BCrypt 密码编码器。
     */
    OwnerController(OwnerStore owners, PasswordEncoder passwords) {
        this.owners = owners;
        this.passwords = passwords;
    }

    /**
     * GET /api/auth/session：返回前端启动所需的会话状态。
     * @param request 用于取出 CSRF Token 属性并判定是否本机。
     * @param principal 当前登录身份；匿名访问时为 null，此时 username 字段为 null。
     * @return 200 与 Session（configured、username、local、csrf），并带 Cache-Control: no-store 禁止缓存。
     * HTTP 语义：成功 200；放行条件为 permitAll，无需认证；读操作幂等、无副作用；不受仅本机限制，但 local 字段会如实反映是否本机，供前端决定是否显示开户与设备管理入口。
     * 失败/边界：若过滤链未把 CSRF Token 放入请求属性，csrf 为 null 会导致 getToken() 空指针；正常配置下 CsrfTokenRequestAttributeHandler 保证该属性存在。
     */
    @GetMapping("/api/auth/session")
    ResponseEntity<Session> session(HttpServletRequest request, Principal principal) {
        // 从请求属性取出过滤链生成的 CSRF Token，下发给 SPA 供后续写请求携带。
        CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        // 响应标记 no-store，避免账户是否配置、登录名等状态被浏览器或代理缓存；configured 表示账户是否已建立，principal 为 null 时 username 为 null。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Session(
                owners.find().isPresent(), principal == null ? null : principal.getName(),
                // local 由 AppSecurity.local 判定，前端据此仅在本机展示开户与设备管理功能；csrf 为下发的令牌值。
                AppSecurity.local(request), csrf.getToken()));
    }

    /**
     * POST /api/auth/setup：在服务端本机创建唯一所有者账户。
     * @param input 请求体 Credentials，含 username 与 password。
     * @param request 用于判定是否为本机请求。
     * @return 成功返回 201 CREATED，无响应体。
     * HTTP 语义：成功 201；放行条件为 permitAll 但强制 AppSecurity.local 为真；非幂等——账户已存在或并发创建成功者返回 409；仅本机限制是本端点的核心前提。
     * 失败行为：非本机 403；用户名或密码不合规 400；账户已存在或插入未生效 409。
     * 边界：用户名限 1..32 个字母、数字及 ._-；密码至少 10 个字符、UTF-8 字节数不超过 72（BCrypt 上限）、且非空白。
     */
    @PostMapping("/api/auth/setup")
    ResponseEntity<Void> setup(@RequestBody Credentials input, HttpServletRequest request) {
        // 仅本机可开户：防止局域网或公网匿名创建所有者账户。
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上创建账户。");
        }
        // 空值归一为空串，再 strip 去首尾空白，避免 null 参与正则或长度判断。
        String username = input.username() == null ? "" : input.username().strip();
        String password = input.password() == null ? "" : input.password();
        // 以 UTF-8 字节数校验密码上限；BCrypt 只处理前 72 字节，超出会被静默截断，故必须显式拦截。
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        // 用户名格式、密码最小长度、字节上限与非空白四项同时校验，任一不满足返回 400。
        if (!username.matches("[\\p{L}\\p{N}_.-]{1,32}") || password.length() < 10 || bytes > 72
                || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "用户名允许字母、数字及 ._-，密码至少 10 个字符且最多 72 个 UTF-8 字节。");
        }
        // 先查再插，并以 owners.create 的返回值兜底：并发开户靠数据库 ON CONFLICT 保证只有一个成功，其余落到这里返回 409。
        if (owners.find().isPresent() || !owners.create(username, passwords.encode(password))) {
            // 账户已存在或插入未生效统一按冲突处理，提示改用登录。
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账户已创建，请登录。");
        }
        // 创建成功返回 201，不返回正文，避免回传任何账户信息。
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    /**
     * 开户请求体：username 与 password 均为可空字符串，合法性由 setup 校验。
     */
    record Credentials(String username, String password) {
    }

    /**
     * 会话探测响应体：configured 是否已开户、username 当前登录名（匿名为 null）、local 是否本机、csrf 供 SPA 写请求使用的令牌。
     */
    record Session(boolean configured, String username, boolean local, String csrf) {
    }
}
