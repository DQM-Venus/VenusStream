package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 集中定义 VenusStream 唯一的 Spring Security 过滤链，把网页与安卓 App 两套认证模型收敛到同一批 /api Controller 之前。
 * 【架构位置】本类是双通道认证的入口：网页走 8090 的 HTTP + Session + CSRF，安卓 App 走 8091 的自签 HTTPS + 证书指纹 pinning + Bearer token，两条通道共用全部业务端点。
 * 【协作类】VenusProperties 提供 lanHttp 局域网放通开关；AppTls 提供 App 专用 HTTPS 端口与自签证书；DeviceAccess 负责设备 token 的颁发与校验；OwnerStore 与 PasswordEncoder 支撑网页单账户登录。
 * 【设计取舍】网页是有状态会话，依赖 Cookie 与 CSRF Token；App 是无状态 Bearer，不依赖会话与 CSRF。二者以 appConnector 精确识别流量是否来自 App 专用端口，从而仅对该端口豁免 CSRF。
 * 【放行规则】permitAll 只放行 SPA 静态资源、开户与会话探测、设备配对入口，以及凭 ticket 播放的匿名原画流；其余请求一律要求已认证。
 * 【并发/无状态】过滤器本身不持有可变请求状态：NetworkAccessFilter 只读请求元数据，DeviceFilter 每请求新建 Authentication 写入 SecurityContextHolder，二者必须可并发复用。
 * 【为什么这样设计】把网络准入与设备鉴权都挂在 CsrfFilter 之前，可在最外层尽早拒绝非法来源，并在授权阶段之前注入身份；权限收敛采用白名单默认拒绝，新增端点不会被意外放通。
 */
@Configuration
class AppSecurity {

    /**
     * 构建并注册整条安全过滤链，是网页与 App 两条认证通道的总装配点。
     * @param http Spring Security 构建器，用于注册自定义过滤器、授权规则、CSRF、登录与异常处理。
     * @param properties 提供 lanHttp（是否放通局域网明文 HTTP）等配置。
     * @param devices 设备凭证服务，供 DeviceFilter 校验 Bearer token 并解析设备身份。
     * @param tls App HTTPS 通道，提供专用端口与证书；端口为 0 表示该通道未启用。
     * @param webRetired 配置项 venus.web-retired，为 true 时禁用网页静态资源、仅保留 /api/ 业务端点。
     * @return 构建好的 SecurityFilterChain，由容器注册为本应用唯一的过滤链。
     * 失败行为：配置冲突或依赖 Bean 缺失会在应用启动期抛出异常，不会降级为静默放行。
     * HTTP 语义：本方法不产生响应体，只定义准入规则；放行后由各 Controller 决定状态码。permitAll 端点无需认证，其余请求需已认证会话或设备身份；幂等性由下游端点保证，此处仅做无副作用过滤；仅本机限制不在此统一处理，而由 NetworkAccessFilter 与 Controller 内的 local 校验分别实施。
     */
    @Bean
    SecurityFilterChain venusSecurity(HttpSecurity http, VenusProperties properties, DeviceAccess devices, AppTls tls,
                                      @Value("${venus.web-retired:false}") boolean webRetired) {
        // 两个自定义过滤器都注册在 CsrfFilter 之前：网络准入要在最外层尽早拒绝非法来源，设备鉴权要在授权阶段之前把身份写入 SecurityContextHolder；若放在 CsrfFilter 之后，App 的 Bearer 请求会先经过 CSRF 处理，也不利于在 authorizeHttpRequests 之前完成身份注入。
        // 同在 CsrfFilter 之前的多个过滤器按注册顺序执行：先添加的 NetworkAccessFilter 先做来源判定，随后 DeviceFilter 校验 Bearer 并注入设备身份，最后才轮到 CSRF 与授权。
        http.addFilterBefore(new NetworkAccessFilter(properties.lanHttp(), webRetired, tls.port()), CsrfFilter.class)
                .addFilterBefore(new DeviceFilter(devices, tls.port()), CsrfFilter.class)
                .authorizeHttpRequests(rules -> rules
                        // permitAll 只列 7 类入口：SPA 首页与入口页、静态资源目录、容器错误页、会话探测、首次开户、设备配对。它们必须在无会话或无 token 时可用；其中开户与设备管理内部另有仅本机校验，配对凭一次性码自证，故不要求认证。
                        // 采用白名单默认拒绝：除此之外的任何请求一律 authenticated，新增端点不会被意外放通。
                        .requestMatchers("/", "/index.html", "/assets/**", "/error", "/api/auth/session",
                                "/api/auth/setup", "/api/app/pair").permitAll()
                        // 同源网页播放可使用登录会话。外部播放器可凭绑定到媒体 ID 的限时票据读取原画流，
                        // 票据由 MediaController.stream 校验。
                        .requestMatchers(HttpMethod.GET, "/api/media/*/stream").permitAll()
                        // HEAD 同样放行，供播放器预探测与 Range 请求使用，票据校验逻辑与 GET 完全一致。
                        .requestMatchers(HttpMethod.HEAD, "/api/media/*/stream").permitAll()
                        // 兜底规则：未命中以上白名单的任何请求都要求已认证，即网页会话或 App 设备身份。
                        .anyRequest().authenticated())
                // 使用 CsrfTokenRequestAttributeHandler：按需生成 CSRF Token 并作为请求属性暴露，供会话探测端点下发给 SPA。
                // 网页保留 CSRF 防护（Cookie 会话会被浏览器自动携带）；仅当 appConnector 三重判断成立，即请求确实来自 App 专用 HTTPS 端口时豁免，因为 App 用 Bearer 而非 Cookie，不存在跨站携带会话的问题。
                .csrf(csrf -> csrf.csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers(request -> appConnector(request, tls.port())))
                // 关闭请求缓存：SPA 是前后端分离调用，不需要登录后重定向回原请求的有状态行为。
                .requestCache(cache -> cache.disable())
                // 把表单登录改造成适合 SPA fetch 的状态码语义：处理地址固定为 /api/auth/login，成功返回 204、失败返回 401，而不是默认的 302 重定向到页面，前端可直接据状态码判断结果；permitAll 允许未认证时调用。
                .formLogin(login -> login.loginProcessingUrl("/api/auth/login")
                        // 成功 204 不返回正文；失败 401 而非跳转登录页，便于 SPA 统一处理认证结果。
                        .successHandler((request, response, auth) -> response.setStatus(204))
                        .failureHandler((request, response, error) -> response.setStatus(401))
                        .permitAll())
                // 登出同样返回 204，避免重定向，供 SPA 以 fetch 调用。
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler((request, response, auth) -> response.setStatus(204)))
                // 未认证或鉴权失败统一返回 401，而非 302 跳转登录页，与 SPA 的状态码约定一致。
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, error) -> response.setStatus(401)));
        return http.build();
    }

    /**
     * 从当前 Principal 中提取设备身份，供 Controller 判断调用方是否为已配对的 App 设备。
     * @param principal 当前请求身份，可能来自网页会话、App 设备认证，或为 null（匿名）。
     * @return 若 principal 是携带 DeviceAccess.Identity 的 Authentication 则返回该身份，否则返回 null。
     * 边界：只做类型判断，不校验 token 有效性；有效性由 DeviceFilter 在认证阶段保证。
     */
    static DeviceAccess.Identity device(java.security.Principal principal) {
        return principal instanceof Authentication authentication
                && authentication.getPrincipal() instanceof DeviceAccess.Identity identity ? identity : null;
    }

    /**
     * 判断当前请求是否来自 App 专用 HTTPS 通道，是区分两条认证通道的唯一依据。
     * @param request 当前 HTTP 请求。
     * @param port App 专用 HTTPS 端口，来自 AppTls.port()；为 0 表示通道未启用。
     * @return 三个条件同时成立时返回 true。
     * 三重判断的意义：port > 0 排除未启用 HTTPS 入口的情况；isSecure 确保走的是 TLS 连接而非明文；getLocalPort 等于该端口确保命中的是 App 专用 connector 而不是主网页端口，避免主端口被误当作 App 通道而豁免 CSRF 或绕过设备鉴权。
     * 边界：port 为负或异常配置时 port > 0 不成立，按未启用处理。
     */
    private static boolean appConnector(HttpServletRequest request, int port) {
        return port > 0 && request.isSecure() && request.getLocalPort() == port;
    }

    /**
     * 在 App 专用 HTTPS 端口上强制 Bearer token 认证，并把设备身份写入安全上下文。
     * 【架构位置】与 NetworkAccessFilter 同挂在 CsrfFilter 之前，且在网络准入之后执行；它只处理 App 通道，网页通道直接放行给 Session/CSRF 链。
     * 【协作】依赖 DeviceAccess 校验 token 摘要、颁发设备身份；依赖 AppTls 端口判断通道。
     * 【设计取舍】App 无状态、无 Cookie，故不用 Session 与 CSRF；采用 Authorization: Bearer 头自报身份，配合证书指纹 pinning 保证传输层可信。
     * 【放行规则】配对端点在 App 端口上匿名放行（此时设备尚无 token，凭一次性配对码自证）；其余请求必须有有效 token 且落在 allowed 白名单内。
     * 【并发】过滤器单例且无可变请求字段，每请求独立创建 SecurityContext，不在实例字段中保存认证结果。
     * 【为什么这样设计】在授权阶段之前注入 Authentication，使后续 authorizeHttpRequests 与 Controller 的 Principal 都能识别设备；同时用端点白名单做二次收敛，即便 token 泄露也只能访问 App 功能所需的端点。
     */
    private static class DeviceFilter extends OncePerRequestFilter {
        // 设备凭证服务，仅用于校验 Bearer token 摘要并解析设备身份；不持有任何会话状态。
        private final DeviceAccess devices;
        // App 专用 HTTPS 端口，与 AppTls.port() 一致，用于 appConnector 判断；0 表示通道未启用。
        private final int port;

        /**
         * 创建设备过滤器。
         * @param devices 设备凭证服务。
         * @param port App 专用 HTTPS 端口，0 表示未启用。
         */
        DeviceFilter(DeviceAccess devices, int port) {
            this.devices = devices;
            this.port = port;
        }

        /**
         * 对每个请求执行 App 通道的设备鉴权，或把网页通道交还给原有过滤链。
         * @param request 当前请求。
         * @param response 当前响应。
         * @param chain 后续过滤器链。
         * 失败行为：App 通道缺少或无效 Bearer 返回 401，端点不在白名单返回 403；网页通道若携带 Bearer 一律 401，防止用 token 旁路 Session。
         * 边界：仅 POST /api/app/pair 在 App 端口匿名放行；其余方法和路径都要先认证再校验 allowed。
         * 成功时把 ROLE_DEVICE 身份写入 SecurityContextHolder 后放行；不改写响应，交由下游生成。
         * 幂等性：本方法无副作用，重复执行结果一致；token 校验只读数据库。
         */
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // 读取 Authorization 头；App 通道要求 Bearer 前缀，网页通道则禁止出现该头。
            String authorization = request.getHeader("Authorization");
            // 非 App 端口即网页通道：不在此做设备认证，交给 Session/CSRF 链处理。
            if (!appConnector(request, port)) {
                // 网页端若擅自携带 Bearer 直接 401，避免用 App token 绕过网页的会话与 CSRF 约束。
                if (authorization != null && authorization.startsWith("Bearer ")) {
                    response.setStatus(401);
                    return;
                }
                // 网页通道无 Bearer，正常放行给后续 Session/CSRF 鉴权。
                chain.doFilter(request, response);
                return;
            }
            // 以下为 App 专用 HTTPS 端口：按请求方法与路径做收敛。
            String uri = request.getRequestURI();
            // 配对端点匿名放行：设备此时尚无 token，凭一次性配对码在 DeviceAccess.pair 中自证。
            if ("POST".equals(request.getMethod()) && "/api/app/pair".equals(uri)) {
                chain.doFilter(request, response);
                return;
            }
            // 除配对外，App 端口所有请求都必须携带 Bearer token，缺失即 401。
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                response.setStatus(401);
                return;
            }
            // 用 token 的 SHA-256 摘要查库；库里从不保存明文 token。
            var identity = devices.authenticate(authorization.substring(7));
            // token 无效或设备已吊销，返回 401。
            if (identity.isEmpty()) {
                response.setStatus(401);
                return;
            }
            // 端点白名单二次收敛：即便 token 有效，只允许访问 App 功能所需的端点，否则 403。
            if (!allowed(request.getMethod(), uri)) {
                response.setStatus(403);
                return;
            }
            // 构造已认证的 Authentication 并写入上下文，供授权规则与 Controller 的 Principal 识别设备身份。
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(identity.get(), null,
                    List.of(new SimpleGrantedAuthority("ROLE_DEVICE"))));
            SecurityContextHolder.setContext(context);
            // 通过全部校验，放行到后续过滤器与 Controller。
            chain.doFilter(request, response);
        }

        /**
         * 按 HTTP 方法给出 App 设备可访问的端点白名单，是 token 之外的第二道权限边界。
         * @param method 请求方法（GET/HEAD/POST/PUT/DELETE 等），按大写字符串比较。
         * @param uri 请求路径，不含查询串；使用 String.matches 做全串匹配，等价于隐式首尾锚定。
         * @return 命中白名单返回 true，否则 false（默认拒绝）。
         * 失败/边界：未知方法、多出路径段、尾斜杠、大小写不符均返回 false；[^/]+ 只匹配单段占位符，不匹配含斜杠的值。
         * 为何用白名单而非黑名单：端点数量多且会增长，白名单默认拒绝可确保新增端点不会自动对设备开放；黑名单容易漏掉新增的写操作或管理端点。
         */
        private static boolean allowed(String method, String uri) {
            // GET 与 HEAD 都视为只读，合并到同一组白名单；HEAD 常用于探测与 Range 请求。
            if (method.equals("GET") || method.equals("HEAD")) {
                // 第 1 段：/api/app/device 设备连通性探测、/api/catalog 媒体目录总览，二者为精确路径。
                return uri.equals("/api/app/device") || uri.equals("/api/catalog")
                        // 第 2 段：/api/folders/{id} 允许读取单个文件夹内容，{id} 为单段非斜杠标识。
                        || uri.matches("/api/folders/[^/]+")
                        // 第 3 段：/api/me 下允许 favorites/continue/history 列表、media/{id} 详情、reading 及 reading/{id} 读取；其余 /api/me 写操作不在此组。
                        || uri.matches("/api/me/(?:favorites|continue|history|media/[^/]+|reading(?:/[^/]+)?)")
                        // 第 4 段：/api/reader/{id} 允许阅读器主信息，以及 gallery/image/thumbnail/text/download/pages/{pageId} 等只读子资源。
                        || uri.matches("/api/reader/[^/]+(?:/(?:gallery|image|thumbnail|text|download|pages/[^/]+))?")
                        // 第 5 段：/api/media/{id} 允许媒体详情，及 stream/thumbnail/audio/neighbors/captions/{trackId}/video-subtitles/{stream}/compatible 等播放只读子资源。
                        || uri.matches("/api/media/[^/]+(?:/(?:stream|thumbnail|audio|neighbors|(?:captions|video-subtitles)/[^/]+|compatible/[^/]+(?:/[^/]+)?))?");
            }
            // 写操作按方法分组，逐一列出 App 确需调用的端点，未列出的一律拒绝。
            return switch (method) {
                // POST 仅允许发起兼容转码与上报播放会话：/api/media/{id}/compatible、/api/me/media/{id}/playback。
                case "POST" -> uri.matches("/api/(?:media/[^/]+/compatible|me/media/[^/]+/playback)");
                // PUT 仅允许 /api/me/{favorites|playback|reading}/{id} 三类单段更新。
                case "PUT" -> uri.matches("/api/me/(?:favorites|playback|reading)/[^/]+");
                // DELETE 仅允许 /api/me/favorites/{id} 与 /api/media/{id}/compatible/{id}。
                case "DELETE" -> uri.matches("/api/(?:me/favorites/[^/]+|media/[^/]+/compatible/[^/]+)");
                // 其余方法（PATCH、OPTIONS 等）默认拒绝，保持白名单收敛。
                default -> false;
            };
        }
    }

    /**
     * 提供全应用统一的密码编码器 Bean，采用 BCrypt。
     * @return BCryptPasswordEncoder 实例，用于开户时编码密码、登录时校验密码。
     * 边界：BCrypt 只处理输入的前 72 字节，故 OwnerController.setup 显式限制密码 UTF-8 字节数不超过 72，避免超长密码被静默截断。
     * 该 Bean 同时被 OwnerController 与 Spring Security 的认证流程使用，编码与校验必须使用同一算法实现。
     */
    @Bean
    PasswordEncoder venusPasswords() {
        return new BCryptPasswordEncoder();
    }

    /**
     * 构建 UserDetailsService，把网页单账户接入 Spring Security 的表单登录。
     * @param owners 单账户存储，账户固定以 id=1 读取。
     * @return 按用户名查找的 UserDetailsService。
     * 失败行为：库中无账户或用户名不匹配时抛 UsernameNotFoundException，由表单登录流程转为 401。
     * 边界：passwordHash 已是 BCrypt 串，交由 PasswordEncoder 校验；writePath 不参与认证；账户角色固定为 OWNER。
     */
    @Bean
    UserDetailsService venusUsers(OwnerStore owners) {
        return username -> owners.find().filter(owner -> owner.username().equals(username))
                .map(owner -> User.withUsername(owner.username()).password(owner.passwordHash()).roles("OWNER").build())
                .orElseThrow(() -> new UsernameNotFoundException("找不到该账户。"));
    }

    /**
     * 判断请求是否来自服务端本机，是开户与设备管理等敏感操作的准入依据。
     * @param request 当前请求。
     * @return serverName 与 remoteAddr 同时满足本机条件时返回 true。
     * 失败/边界：remoteAddr 无法解析为 InetAddress（UnknownHostException）时按非本机处理，返回 false。
     * 为何同时校验两者：serverName 取自 Host 头，用于确认请求是以本机名寻址，而非通过局域网域名或其它主机名连入；remoteAddr 是 TCP 对端地址，确认连接确实起自回环接口。只校验其一会留下伪造空间，二者结合才能把仅本机限定在本机回环上。
     */
    static boolean local(HttpServletRequest request) {
        // Host 名白名单只接受 localhost、127.0.0.1、::1 及其方括号写法；其它域名或 IP 一律不算本机。
        if (!Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(request.getServerName())) {
            return false;
        }
        try {
            // 再校验 TCP 对端确为回环地址，避免仅凭 Host 头伪造本机身份。
            return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress();
        // 对端地址无法解析时保守返回 false。
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    /**
     * 判断明文 HTTP 请求是否为用服务器本机局域网 IPv4 地址直连的合法局域网访问。
     * @param request 当前请求。
     * @return 直连本机局域网 IP 且对端与本机某网卡处于同一私网子网时返回 true。
     * 失败/边界：非 IPv4、网卡查不到、地址解析或网卡枚举异常（UnknownHostException/SocketException）均返回 false。
     * 为何要求 localAddr 等于 serverName：确保 Host 头就是本机实际局域网 IP 而不是任意域名。这样可阻断 DNS rebinding——攻击者把域名解析到本机内网 IP，浏览器却带着外部域名的 Host 头访问，若不校验就会把外部发起的请求误判为局域网直连。
     */
    private static boolean privateLan(HttpServletRequest request) {
        // 局域网 HTTP 只接受使用本机局域网 IP 的直连请求。
        // 要求 Host 名与本机收包地址完全一致：只认 IP 直连，拒绝用域名做 Host 的 DNS rebinding 式绕过。
        if (!request.getLocalAddr().equals(request.getServerName())) return false;
        try {
            // 仅接受 IPv4：本机地址与对端地址都必须是 Inet4Address，IPv6 局域网不在放通范围。
            if (!(InetAddress.getByName(request.getLocalAddr()) instanceof Inet4Address address)
                    || !(InetAddress.getByName(request.getRemoteAddr()) instanceof Inet4Address remote)) {
                return false;
            }
            // 由本机地址反查网卡，用于取得该网卡上配置的真实子网前缀长度。
            NetworkInterface network = NetworkInterface.getByInetAddress(address);
            // 逐个比对网卡绑定地址：地址一致且对端与本机处于同一私网子网才放行。
            return network != null && network.getInterfaceAddresses().stream().anyMatch(binding ->
                    address.equals(binding.getAddress()) && samePrivateSubnet(address, remote, binding.getNetworkPrefixLength()));
        // 地址解析或网卡枚举异常一律按非法来源拒绝。
        } catch (UnknownHostException | SocketException exception) {
            return false;
        }
    }

    /**
     * 用子网前缀匹配判断两个 IPv4 地址是否处于同一私网网段。
     * @param address 本机局域网 IPv4 地址。
     * @param remote 对端 IPv4 地址。
     * @param prefixLength 网卡配置的网络前缀长度，合法范围 1..32。
     * @return 两地址均为 RFC1918 私网地址且网络前缀完全相同时返回 true。
     * 边界：任一地址非 site-local，或 prefixLength 越界（小于 1 或大于 32）直接返回 false。
     */
    static boolean samePrivateSubnet(Inet4Address address, Inet4Address remote, int prefixLength) {
        // 先卡边界：只认 RFC1918 私网地址；prefixLength 限制在 1..32。若允许 0，则 32-0=32，而 Java 对 int 的移位量按 32 取模，>>> 32 等价于 >>> 0，会把全地址匹配误判为两地址必须全等；若超过 32 则移位量为负，同样因取模得到错误的前缀比较。
        if (!address.isSiteLocalAddress() || !remote.isSiteLocalAddress() || prefixLength < 1 || prefixLength > 32) {
            return false;
        }
        // ByteBuffer.wrap(...).getInt() 把 4 字节 IPv4 地址按大端读成一个 int，便于整体位运算。
        int localBits = ByteBuffer.wrap(address.getAddress()).getInt();
        int remoteBits = ByteBuffer.wrap(remote.getAddress()).getInt();
        // XOR 使两地址相同的比特为 0、不同的为 1；无符号右移 (32-prefixLength) 位把主机位全部移出，只保留网络前缀的差异位；结果为 0 即表示前缀完全一致，也就是同一子网。用无符号右移而非带符号右移，避免最高位为 1 的地址被符号扩展污染。
        return ((localBits ^ remoteBits) >>> (32 - prefixLength)) == 0;
    }

    /**
     * 在网络层做准入控制，是最外层过滤器，决定请求是否允许进入后续认证与业务链。
     * 【架构位置】挂在 CsrfFilter 之前、且先于 DeviceFilter 执行；在请求抵达任何 Controller 前完成来源判定。
     * 【协作】读取 VenusProperties.lanHttp、webRetired 与 AppTls 端口；复用 AppSecurity 的 local/privateLan/appConnector 做地址判定。
     * 【放行规则】App HTTPS 端口只接受本机或同一私网子网的来源；明文 HTTP 只接受本机，或在 lanHttp 开启且网页未退役时接受局域网直连；其余一律 403。webRetired 为真时只保留 /api/ 路径，静态网页返回 404。
     * 【并发/无状态】仅三个 final 配置字段，不保存请求状态，可安全并发。
     * 【为什么这样设计】把来源限制放在最前面，能在最便宜的位置拒绝公网或伪造来源，减少后续过滤器与数据库的无效开销；与 Controller 的仅本机校验形成纵深防御。
     */
    private static class NetworkAccessFilter extends OncePerRequestFilter {
        // 是否放通局域网明文 HTTP 访问；来自 VenusProperties.lanHttp，关闭时明文只限本机。
        private final boolean lanHttp;
        // 网页端是否已退役：为 true 时丢弃非 /api/ 的静态资源请求。
        private final boolean webRetired;
        // App 专用 HTTPS 端口，用于识别 App 通道；0 表示未启用。
        private final int appPort;

        /**
         * 创建网络准入过滤器。
         * @param lanHttp 是否放通局域网明文 HTTP。
         * @param webRetired 网页端是否已退役。
         * @param appPort App 专用 HTTPS 端口，0 表示未启用。
         */
        NetworkAccessFilter(boolean lanHttp, boolean webRetired, int appPort) {
            this.lanHttp = lanHttp;
            this.webRetired = webRetired;
            this.appPort = appPort;
        }

        /**
         * 对每个请求校验来源网络，拒绝后直接写 403，通过则放行。
         * @param request 当前请求。
         * @param response 当前响应。
         * @param chain 后续过滤器链。
         * 失败行为：不满足来源条件返回 403 并附 JSON 说明；webRetired 为真且路径不以 /api/ 开头返回 404。
         * 边界：判定只依赖请求元数据（Host、地址、端口、是否 TLS、URI），不读取请求体，因此对所有方法一致；本方法无副作用、幂等。
         * 成功时不改写响应，交给下游生成。
         */
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // 两段拒绝条件：其一是 App HTTPS 端口却来自非本机、非同一私网子网；其二是明文 HTTP 却非本机，且不满足 lanHttp 开启、网页未退役、同一私网子网三项同时成立的局域网放通。
            if ((appConnector(request, appPort) && !local(request) && !privateLan(request))
                    || (!request.isSecure() && !local(request) && !(lanHttp && !webRetired && privateLan(request)))) {
                // 以 403 明确告知需改用 HTTPS 或用服务器局域网 IPv4 直连，避免模糊拒绝。
                response.setStatus(403);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"detail\":\"此地址需要使用 HTTPS，或在同一局域网通过服务器的 IPv4 地址访问。\"}");
                return;
            }
            // 网页退役时只保留 /api/ 业务端点，静态页面与资源一律 404，缩小对外暴露面。
            if (webRetired && !request.getRequestURI().startsWith("/api/")) {
                response.setStatus(404);
                return;
            }
            // 通过全部来源校验，放行到 DeviceFilter、CSRF 与后续过滤链。
            chain.doFilter(request, response);
        }
    }
}
