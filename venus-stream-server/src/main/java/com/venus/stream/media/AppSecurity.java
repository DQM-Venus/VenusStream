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

@Configuration
class AppSecurity {

    @Bean
    SecurityFilterChain venusSecurity(HttpSecurity http, VenusProperties properties, DeviceAccess devices, AppTls tls,
                                      @Value("${venus.web-retired:false}") boolean webRetired) {
        http.addFilterBefore(new NetworkAccessFilter(properties.lanHttp(), webRetired, tls.port()), CsrfFilter.class)
                .addFilterBefore(new DeviceFilter(devices, tls.port()), CsrfFilter.class)
                .authorizeHttpRequests(rules -> rules
                        .requestMatchers("/", "/index.html", "/assets/**", "/error", "/api/auth/session",
                                "/api/auth/setup", "/api/app/pair").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/media/*/stream").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/api/media/*/stream").permitAll()
                        .anyRequest().authenticated())
                .csrf(csrf -> csrf.csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
                        .ignoringRequestMatchers(request -> appConnector(request, tls.port())))
                .requestCache(cache -> cache.disable())
                .formLogin(login -> login.loginProcessingUrl("/api/auth/login")
                        .successHandler((request, response, auth) -> response.setStatus(204))
                        .failureHandler((request, response, error) -> response.setStatus(401))
                        .permitAll())
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .logoutSuccessHandler((request, response, auth) -> response.setStatus(204)))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, error) -> response.setStatus(401)));
        return http.build();
    }

    static DeviceAccess.Identity device(java.security.Principal principal) {
        return principal instanceof Authentication authentication
                && authentication.getPrincipal() instanceof DeviceAccess.Identity identity ? identity : null;
    }

    private static boolean appConnector(HttpServletRequest request, int port) {
        return port > 0 && request.isSecure() && request.getLocalPort() == port;
    }

    private static class DeviceFilter extends OncePerRequestFilter {
        private final DeviceAccess devices;
        private final int port;

        DeviceFilter(DeviceAccess devices, int port) {
            this.devices = devices;
            this.port = port;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            String authorization = request.getHeader("Authorization");
            if (!appConnector(request, port)) {
                if (authorization != null && authorization.startsWith("Bearer ")) {
                    response.setStatus(401);
                    return;
                }
                chain.doFilter(request, response);
                return;
            }
            String uri = request.getRequestURI();
            if ("POST".equals(request.getMethod()) && "/api/app/pair".equals(uri)) {
                chain.doFilter(request, response);
                return;
            }
            if (authorization == null || !authorization.startsWith("Bearer ")) {
                response.setStatus(401);
                return;
            }
            var identity = devices.authenticate(authorization.substring(7));
            if (identity.isEmpty()) {
                response.setStatus(401);
                return;
            }
            if (!allowed(request.getMethod(), uri)) {
                response.setStatus(403);
                return;
            }
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(identity.get(), null,
                    List.of(new SimpleGrantedAuthority("ROLE_DEVICE"))));
            SecurityContextHolder.setContext(context);
            chain.doFilter(request, response);
        }

        private static boolean allowed(String method, String uri) {
            if (method.equals("GET") || method.equals("HEAD")) {
                return uri.equals("/api/app/device") || uri.equals("/api/catalog")
                        || uri.matches("/api/folders/[^/]+")
                        || uri.matches("/api/me/(?:favorites|continue|history|media/[^/]+|reading(?:/[^/]+)?)")
                        || uri.matches("/api/reader/[^/]+(?:/(?:gallery|image|thumbnail|text|download|pages/[^/]+))?")
                        || uri.matches("/api/media/[^/]+(?:/(?:stream|thumbnail|audio|neighbors|(?:captions|video-subtitles)/[^/]+|compatible/[^/]+(?:/[^/]+)?))?");
            }
            return switch (method) {
                case "POST" -> uri.matches("/api/(?:media/[^/]+/compatible|me/media/[^/]+/playback)");
                case "PUT" -> uri.matches("/api/me/(?:favorites|playback|reading)/[^/]+");
                case "DELETE" -> uri.matches("/api/(?:me/favorites/[^/]+|media/[^/]+/compatible/[^/]+)");
                default -> false;
            };
        }
    }

    @Bean
    PasswordEncoder venusPasswords() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService venusUsers(OwnerStore owners) {
        return username -> owners.find().filter(owner -> owner.username().equals(username))
                .map(owner -> User.withUsername(owner.username()).password(owner.passwordHash()).roles("OWNER").build())
                .orElseThrow(() -> new UsernameNotFoundException("找不到该账户。"));
    }

    static boolean local(HttpServletRequest request) {
        if (!Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(request.getServerName())) {
            return false;
        }
        try {
            return InetAddress.getByName(request.getRemoteAddr()).isLoopbackAddress();
        } catch (UnknownHostException exception) {
            return false;
        }
    }

    private static boolean privateLan(HttpServletRequest request) {
        // 局域网 HTTP 只接受使用本机局域网 IP 的直连请求。
        if (!request.getLocalAddr().equals(request.getServerName())) return false;
        try {
            if (!(InetAddress.getByName(request.getLocalAddr()) instanceof Inet4Address address)
                    || !(InetAddress.getByName(request.getRemoteAddr()) instanceof Inet4Address remote)) {
                return false;
            }
            NetworkInterface network = NetworkInterface.getByInetAddress(address);
            return network != null && network.getInterfaceAddresses().stream().anyMatch(binding ->
                    address.equals(binding.getAddress()) && samePrivateSubnet(address, remote, binding.getNetworkPrefixLength()));
        } catch (UnknownHostException | SocketException exception) {
            return false;
        }
    }

    static boolean samePrivateSubnet(Inet4Address address, Inet4Address remote, int prefixLength) {
        if (!address.isSiteLocalAddress() || !remote.isSiteLocalAddress() || prefixLength < 1 || prefixLength > 32) {
            return false;
        }
        int localBits = ByteBuffer.wrap(address.getAddress()).getInt();
        int remoteBits = ByteBuffer.wrap(remote.getAddress()).getInt();
        return ((localBits ^ remoteBits) >>> (32 - prefixLength)) == 0;
    }

    private static class NetworkAccessFilter extends OncePerRequestFilter {
        private final boolean lanHttp;
        private final boolean webRetired;
        private final int appPort;

        NetworkAccessFilter(boolean lanHttp, boolean webRetired, int appPort) {
            this.lanHttp = lanHttp;
            this.webRetired = webRetired;
            this.appPort = appPort;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if ((appConnector(request, appPort) && !local(request) && !privateLan(request))
                    || (!request.isSecure() && !local(request) && !(lanHttp && !webRetired && privateLan(request)))) {
                response.setStatus(403);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write("{\"detail\":\"此地址需要使用 HTTPS，或在同一局域网通过服务器的 IPv4 地址访问。\"}");
                return;
            }
            if (webRetired && !request.getRequestURI().startsWith("/api/")) {
                response.setStatus(404);
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
