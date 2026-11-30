package com.venus.stream.media;

import com.venus.stream.VenusProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.apache.catalina.connector.Connector;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

@Component
final class AppTls implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    private static final String ALIAS = "venusstream";
    private static final String PASSWORD = "venusstream-local";
    private final int port;
    private final KeyStore identity;
    private final String fingerprint;

    AppTls(VenusProperties properties, @Value("${venus.app-https-port:0}") int port)
            throws GeneralSecurityException, IOException, InterruptedException {
        this.port = port;
        if (port == 0) {
            identity = null;
            fingerprint = null;
            return;
        }
        Path directory = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize());
        identity = openIdentity(directory.resolve("app-identity.p12"));
        fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getCertificate(ALIAS).getEncoded()));
    }

    private static KeyStore openIdentity(Path path)
            throws IOException, InterruptedException, GeneralSecurityException {
        if (!Files.exists(path)) {
            Path temporary = Files.createTempDirectory(path.getParent(), ".app-identity-");
            Path generated = temporary.resolve("identity.p12");
            Process process = null;
            try {
                Path bin = Path.of(System.getProperty("java.home"), "bin");
                Path keytool = Files.isRegularFile(bin.resolve("keytool.exe"))
                        ? bin.resolve("keytool.exe") : bin.resolve("keytool");
                process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", ALIAS,
                        "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "3650",
                        "-dname", "CN=VenusStream", "-ext", "EKU=serverAuth",
                        "-storetype", "PKCS12", "-keystore", generated.toString(),
                        "-storepass", PASSWORD, "-keypass", PASSWORD)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(25, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IOException("无法生成 App 的 HTTPS 证书，请检查 JDK 和数据目录权限。");
                }
                try {
                    Files.move(generated, path, StandardCopyOption.ATOMIC_MOVE);
                } catch (FileAlreadyExistsException exception) {
                    if (!Files.isRegularFile(path)) throw exception;
                }
            } finally {
                if (process != null && process.isAlive()) process.destroyForcibly();
                Files.deleteIfExists(generated);
                Files.deleteIfExists(temporary);
            }
        }
        return KeyStore.getInstance(path.toFile(), PASSWORD.toCharArray());
    }

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        if (port == 0) return;
        Connector connector = new Connector(Http11NioProtocol.class.getName());
        connector.setPort(port);
        connector.setScheme("https");
        connector.setSecure(true);
        var protocol = (Http11NioProtocol) connector.getProtocolHandler();
        protocol.setSSLEnabled(true);
        SSLHostConfig host = new SSLHostConfig();
        host.setProtocols("TLSv1.2,+TLSv1.3");
        var certificate = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.EC);
        certificate.setCertificateKeystore(identity);
        certificate.setCertificateKeyAlias(ALIAS);
        certificate.setCertificateKeyPassword(PASSWORD);
        certificate.setCertificateKeystorePassword(PASSWORD);
        host.addCertificate(certificate);
        protocol.addSslHostConfig(host);
        factory.addAdditionalConnectors(connector);
    }

    int port() {
        return port;
    }

    String fingerprint() {
        return fingerprint;
    }
}
