package com.venus.stream.media;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.qrcode.QRCodeWriter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.util.Base64;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * 提供设备配对的二维码生成、设备管理与配对换 token 等 /api/app 端点。
 * 【架构位置】前半是仅本机的管理端点（供 8090 网页管理界面调用），后半 /api/app/pair 与 /api/app/device 面向 8091 App 专用 HTTPS 通道。
 * 【协作】DeviceAccess 负责配对码与 token；AppTls 提供端口与证书指纹写入二维码；AppSecurity.local 实施仅本机判定。
 * 【设计取舍】二维码里同时携带服务器地址、证书指纹与一次性配对码，App 一次扫码即可完成地址发现、pinning 与换 token；管理端点全部要求本机，配对端点则要求走 App HTTPS 端口。
 * 【约束】生成二维码的前提是仅本机且 App HTTPS 入口已启用（port 非 0），否则指纹为空或二维码无效。
 * 【为什么这样设计】把证书指纹和临时凭据放进二维码，可免去手工录入地址与证书，同时让准入依赖物理接触服务端电脑。
 */
@RestController
final class DeviceController {
    // 设备凭证服务：生成配对码、登记设备、列出与吊销设备。
    private final DeviceAccess devices;
    // App HTTPS 通道：提供端口与证书指纹，二维码与配对校验都依赖它。
    private final AppTls tls;

    /**
     * 注入设备凭证服务与 App HTTPS 通道。
     * @param devices 设备凭证服务。
     * @param tls App HTTPS 通道。
     */
    DeviceController(DeviceAccess devices, AppTls tls) {
        this.devices = devices;
        this.tls = tls;
    }

    /**
     * POST /api/app/admin/pairing：在服务端本机生成配对二维码。
     * @param input 请求体 Address，含管理员选择的服务器局域网 IPv4 地址。
     * @param request 用于仅本机判定。
     * @return 200 与 Pairing（venusstream 配对链接、过期时间、PNG 二维码的 Base64），带 no-store。
     * HTTP 语义：成功 200；放行条件为仅本机且 App HTTPS 入口已启用；非幂等——每次生成新的一次性配对码与二维码；仅本机限制由 requireLocal 强制。
     * 失败行为：非本机 403；port 为 0 时 503；地址格式或归属不合要求 400；二维码生成失败抛 IOException 或 WriterException。
     * 边界：地址必须是本机网卡上、属于 site-local 的 IPv4；二维码把指纹与配对码一并交给 App 做 pinning 与换 token。
     */
    @PostMapping("/api/app/admin/pairing")
    ResponseEntity<Pairing> offer(@RequestBody Address input, HttpServletRequest request)
            throws IOException, WriterException {
        // 管理端点只能从服务端电脑发起。
        requireLocal(request);
        // 必须已启用 App HTTPS 入口：port 为 0 时既无端口也无证书指纹，无法构造有效二维码，故返回 503。
        if (tls.port() == 0) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App 的 HTTPS 入口尚未启用。");
        // 地址为空时归一为空串并 strip，交给后续格式与归属校验。
        String address = input.address() == null ? "" : input.address().strip();
        // 仅校验四段点分十进制格式；每段是否不超过 255 由后面的 InetAddress 与本机网卡校验兜底。
        if (!address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) throw invalidAddress();
        InetAddress host;
        try {
            // 把字符串解析为 InetAddress；格式虽过正则但未必是合法 IP，解析失败返回 400。
            host = InetAddress.getByName(address);
        } catch (UnknownHostException exception) {
            throw invalidAddress();
        }
        // 三重归属校验：必须是 IPv4、必须是 site-local 私网地址、且必须是本机网卡上配置的地址，防止把二维码指向外部主机。
        if (!(host instanceof Inet4Address) || !host.isSiteLocalAddress()
                || NetworkInterface.getByInetAddress(host) == null) throw invalidAddress();
        // 向 DeviceAccess 申请一次性配对码（5 分钟有效、受 32 并发上限约束）。
        var pairing = devices.offer();
        // 构造 venusstream 配对链接：server 为 https 加本机 IP 加 App 端口，随附证书指纹与一次性码，供 App 完成地址发现、pinning 与换 token。
        String link = UriComponentsBuilder.fromUriString("venusstream://pair")
                .queryParam("server", "https://" + host.getHostAddress() + ":" + tls.port())
                .queryParam("fingerprint", tls.fingerprint()).queryParam("code", pairing.code())
                .build().encode().toUriString();
        // 用 ZXing 把链接编码为 360x360 的 PNG 二维码。
        var output = new ByteArrayOutputStream();
        MatrixToImageWriter.writeToStream(new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 360, 360),
                "PNG", output);
        // 响应 no-store，避免含一次性码与指纹的二维码被缓存；qrPng 为 PNG 的 Base64。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Pairing(link, pairing.expiresAt(), Base64.getEncoder().encodeToString(output.toByteArray())));
    }

    /**
     * GET /api/app/admin/devices：列出已配对设备。
     * @param request 用于仅本机判定。
     * @return 200 与设备列表，带 no-store。
     * HTTP 语义：成功 200；放行条件仅本机；读操作幂等。
     * 失败行为：非本机 403。
     */
    @GetMapping("/api/app/admin/devices")
    ResponseEntity<List<DeviceAccess.Device>> list(HttpServletRequest request) {
        requireLocal(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(devices.list());
    }

    /**
     * DELETE /api/app/admin/devices/{id}：吊销设备。
     * @param id 设备 UUID 路径参数。
     * @param request 用于仅本机判定。
     * @return 204 无正文。
     * HTTP 语义：成功 204；仅本机；幂等（重复删除结果一致）。
     * 失败行为：非本机 403。
     */
    @DeleteMapping("/api/app/admin/devices/{id}")
    ResponseEntity<Void> revoke(@PathVariable String id, HttpServletRequest request) {
        // 与 list 同为管理端点，先强制仅本机。
        requireLocal(request);
        // 删除设备后其 token 摘要记录消失，该设备后续请求将认证失败。
        devices.revoke(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * POST /api/app/pair：App 用二维码里的配对码换取 Bearer token。
     * @param input 请求体 Pair，含配对码与设备名。
     * @param request 用于校验请求确实来自 App 专用 HTTPS 端口。
     * @return 200 与 DeviceToken（设备 id 与明文 token），带 no-store。
     * HTTP 语义：成功 200；放行条件为 permitAll 且必须 isSecure 且本地端口等于 App 端口（即走 8091），不要求 Bearer；非幂等——配对码一次性，重复兑换返回 401；不是仅本机限制，但要求 App HTTPS 通道。
     * 失败行为：不是 App HTTPS 端口 403；配对码过期、已用或非法 401（由 DeviceAccess.pair 抛出）。
     * 边界：此处只校验端口与 TLS，配对码有效性交给 DeviceAccess；token 明文仅在此响应中出现一次。
     */
    @PostMapping("/api/app/pair")
    ResponseEntity<DeviceAccess.DeviceToken> pair(@RequestBody Pair input, HttpServletRequest request) {
        // 必须经 App 专用 HTTPS 端口配对：isSecure 排除明文、端口相等排除主网页端口，确保配对码只在受 pinning 保护的通道上使用。
        if (!request.isSecure() || request.getLocalPort() != tls.port()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请通过 App 的 HTTPS 入口配对。");
        }
        // 兑换配对码并返回 token；响应 no-store 防止 token 被缓存。
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(devices.pair(input.code(), input.name()));
    }

    /**
     * GET /api/app/device：App 设备连通性与身份探测端点。
     * @return 恒为 204 无正文。
     * HTTP 语义：成功 204；放行条件依赖前置鉴权——App 端口需有效 Bearer 且在 allowed 白名单内，网页端口需已认证会话；读操作幂等、无副作用。
     * 边界：方法体不读取请求，真正的鉴权在 AppSecurity.DeviceFilter 与 authorizeHttpRequests 中完成。
     */
    @GetMapping("/api/app/device")
    ResponseEntity<Void> device() {
        return ResponseEntity.noContent().build();
    }

    /**
     * 强制管理端点仅允许本机访问。
     * @param request 当前请求。
     * 失败行为：非本机抛 403。
     * 边界：复用 AppSecurity.local，同时校验 Host 名白名单与回环对端地址。
     */
    private static void requireLocal(HttpServletRequest request) {
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上管理设备。");
        }
    }

    /**
     * 构造地址非法的统一 400 异常。
     * @return 带请选择这台电脑的局域网 IPv4 地址提示的 ResponseStatusException。
     */
    private static ResponseStatusException invalidAddress() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择这台电脑的局域网 IPv4 地址。");
    }

    // 二维码生成请求体：管理员选择的一个局域网 IPv4 地址字符串。
    record Address(String address) {}
    // 配对请求体：code 为二维码中的一次性配对码，name 为可空的设备名。
    record Pair(String code, String name) {}
    // 二维码响应体：link 为 venusstream 配对链接，expiresAt 为配对码绝对过期时间（毫秒），qrPng 为 PNG 的 Base64。
    record Pairing(String link, long expiresAt, String qrPng) {}
}
