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

@RestController
class OwnerController {

    private final OwnerStore owners;
    private final PasswordEncoder passwords;

    OwnerController(OwnerStore owners, PasswordEncoder passwords) {
        this.owners = owners;
        this.passwords = passwords;
    }

    @GetMapping("/api/auth/session")
    ResponseEntity<Session> session(HttpServletRequest request, Principal principal) {
        CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Session(
                owners.find().isPresent(), principal == null ? null : principal.getName(),
                AppSecurity.local(request), csrf.getToken()));
    }

    @PostMapping("/api/auth/setup")
    ResponseEntity<Void> setup(@RequestBody Credentials input, HttpServletRequest request) {
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上创建账户。");
        }
        String username = input.username() == null ? "" : input.username().strip();
        String password = input.password() == null ? "" : input.password();
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (!username.matches("[\\p{L}\\p{N}_.-]{1,32}") || password.length() < 10 || bytes > 72
                || password.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "用户名允许字母、数字及 ._-，密码至少 10 个字符且最多 72 个 UTF-8 字节。");
        }
        if (owners.find().isPresent() || !owners.create(username, passwords.encode(password))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "账户已创建，请登录。");
        }
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    record Credentials(String username, String password) {
    }

    record Session(boolean configured, String username, boolean local, String csrf) {
    }
}
