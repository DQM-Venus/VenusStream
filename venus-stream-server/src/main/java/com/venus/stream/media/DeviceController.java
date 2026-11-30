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

@RestController
final class DeviceController {
    private final DeviceAccess devices;
    private final AppTls tls;

    DeviceController(DeviceAccess devices, AppTls tls) {
        this.devices = devices;
        this.tls = tls;
    }

    @PostMapping("/api/app/admin/pairing")
    ResponseEntity<Pairing> offer(@RequestBody Address input, HttpServletRequest request)
            throws IOException, WriterException {
        requireLocal(request);
        if (tls.port() == 0) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "App 的 HTTPS 入口尚未启用。");
        String address = input.address() == null ? "" : input.address().strip();
        if (!address.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) throw invalidAddress();
        InetAddress host;
        try {
            host = InetAddress.getByName(address);
        } catch (UnknownHostException exception) {
            throw invalidAddress();
        }
        if (!(host instanceof Inet4Address) || !host.isSiteLocalAddress()
                || NetworkInterface.getByInetAddress(host) == null) throw invalidAddress();
        var pairing = devices.offer();
        String link = UriComponentsBuilder.fromUriString("venusstream://pair")
                .queryParam("server", "https://" + host.getHostAddress() + ":" + tls.port())
                .queryParam("fingerprint", tls.fingerprint()).queryParam("code", pairing.code())
                .build().encode().toUriString();
        var output = new ByteArrayOutputStream();
        MatrixToImageWriter.writeToStream(new QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 360, 360),
                "PNG", output);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Pairing(link, pairing.expiresAt(), Base64.getEncoder().encodeToString(output.toByteArray())));
    }

    @GetMapping("/api/app/admin/devices")
    ResponseEntity<List<DeviceAccess.Device>> list(HttpServletRequest request) {
        requireLocal(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(devices.list());
    }

    @DeleteMapping("/api/app/admin/devices/{id}")
    ResponseEntity<Void> revoke(@PathVariable String id, HttpServletRequest request) {
        requireLocal(request);
        devices.revoke(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/app/pair")
    ResponseEntity<DeviceAccess.DeviceToken> pair(@RequestBody Pair input, HttpServletRequest request) {
        if (!request.isSecure() || request.getLocalPort() != tls.port()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请通过 App 的 HTTPS 入口配对。");
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(devices.pair(input.code(), input.name()));
    }

    @GetMapping("/api/app/device")
    ResponseEntity<Void> device() {
        return ResponseEntity.noContent().build();
    }

    private static void requireLocal(HttpServletRequest request) {
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上管理设备。");
        }
    }

    private static ResponseStatusException invalidAddress() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择这台电脑的局域网 IPv4 地址。");
    }

    record Address(String address) {}
    record Pair(String code, String name) {}
    record Pairing(String link, long expiresAt, String qrPng) {}
}
