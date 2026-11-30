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

/**
 * 为安卓 App 生成并挂载自签 HTTPS 证书，同时导出证书指纹供 App 做证书 pinning。
 * 【架构位置】作为 WebServerFactoryCustomizer 在 Tomcat 启动时追加一个独立 HTTPS connector（默认 8091），与主网页 HTTP 端口并存；AppSecurity 依该端口区分 App 通道。
 * 【协作】VenusProperties.dataDir 提供证书持久化目录；DeviceController 把 fingerprint 写进配对二维码；AppSecurity.appConnector 用 port 判定请求是否来自该通道。
 * 【设计取舍】不引入 CA 与公网域名，改用自签证书加指纹 pinning：App 只信任二维码里携带的这张证书指纹，从而在不依赖系统信任链的前提下防中间人。
 * 【约束】证书私钥与 keystore 口令都落在本机数据目录，安全性依赖目录文件权限；端口为 0 时整个 App HTTPS 通道关闭。
 * 【并发/无状态】构造期一次性生成或加载证书，之后只暴露只读的 port 与 fingerprint，运行期不改动状态。
 * 【为什么这样设计】把证书生成放在应用内可免手工配置 keytool；用独立 connector 可让网页与 App 的 TLS 策略互不干扰。
 */
@Component
final class AppTls implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {
    // 证书在 PKCS12 keystore 中的条目别名；生成、加载、Tomcat 引用三处必须保持一致。
    private static final String ALIAS = "venusstream";
    // keystore 与私钥的口令，固定常量、并非机密，作用是让 keytool 与 Tomcat 能打开本地 p12；真正的信任锚是证书指纹而非此口令。风险边界：能读取数据目录者可解开 p12 取到私钥，故须依赖目录权限保护，不能把该口令当作安全边界。
    private static final String PASSWORD = "venusstream-local";
    // App 专用 HTTPS 端口，来自 venus.app-https-port；0 表示禁用该通道，不生成证书、不追加 connector。
    private final int port;
    // 加载后的 PKCS12 KeyStore，交给 Tomcat 作为服务端证书来源；port 为 0 时为 null。
    private final KeyStore identity;
    // 证书 DER 编码的 SHA-256 十六进制指纹，随配对二维码交给 App 做 pinning；port 为 0 时为 null。
    private final String fingerprint;

    /**
     * 按配置决定是否启用 App HTTPS 通道，并初始化证书与指纹。
     * @param properties 提供 dataDir，作为证书持久化目录。
     * @param port App HTTPS 端口，0 表示禁用。
     * 失败行为：目录创建、keytool 调用、keystore 加载或 SHA-256 不可用时抛出相应受检异常，应用启动失败，不会以无证书状态继续。
     * 边界：port 为 0 时 identity 与 fingerprint 均置 null 并提前返回，不触碰磁盘。
     */
    AppTls(VenusProperties properties, @Value("${venus.app-https-port:0}") int port)
            throws GeneralSecurityException, IOException, InterruptedException {
        this.port = port;
        // 端口 0 表示禁用：不生成证书、不加载 keystore，fingerprint 保持 null。
        if (port == 0) {
            identity = null;
            fingerprint = null;
            return;
        }
        // 数据目录可能尚不存在，先递归创建并规范化路径，作为证书持久化位置。
        Path directory = Files.createDirectories(properties.dataDir().toAbsolutePath().normalize());
        // 打开（必要时先生成）app-identity.p12；已存在则复用，避免证书轮换导致 App 端 pinning 失效。
        identity = openIdentity(directory.resolve("app-identity.p12"));
        // 指纹基于证书 getEncoded() 的 DER 字节做 SHA-256；App 配对后按同样算法校验服务端证书，实现 pinning。
        fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getCertificate(ALIAS).getEncoded()));
    }

    /**
     * 确保 app-identity.p12 存在并将其作为 KeyStore 载入；不存在时先调用 JDK 自带 keytool 生成自签证书。
     * @param path 目标 p12 文件路径。
     * @return 已载入的 PKCS12 KeyStore。
     * 失败行为：keytool 缺失、超时（25 秒）或非零退出、文件移动失败、keystore 口令或格式错误时抛 IOException 或 GeneralSecurityException。
     * 边界：对并发首次启动，用 ATOMIC_MOVE 与 FileAlreadyExistsException 兜底，保证多个进程同时生成时只有一个文件生效。
     */
    private static KeyStore openIdentity(Path path)
            throws IOException, InterruptedException, GeneralSecurityException {
        // 已存在则直接复用，避免每次启动都轮换证书导致 App 端 pinning 失效。
        if (!Files.exists(path)) {
            // 在系统临时目录先生成，成功后原子移动到目标路径，避免半成品 p12 被其它进程读到。
            Path temporary = Files.createTempDirectory(path.getParent(), ".app-identity-");
            Path generated = temporary.resolve("identity.p12");
            Process process = null;
            try {
                // 定位当前 JDK 的 bin 目录，优先用 Windows 的 keytool.exe，否则用无扩展名的 keytool。
                Path bin = Path.of(System.getProperty("java.home"), "bin");
                Path keytool = Files.isRegularFile(bin.resolve("keytool.exe"))
                        ? bin.resolve("keytool.exe") : bin.resolve("keytool");
                // 生成自签密钥对：EC 算法 secp256r1（密钥短、性能好）、有效期 3650 天、EKU 限定 serverAuth、PKCS12 存储；storepass 与 keypass 均用 PASSWORD；同时丢弃子进程输出以免管道写满阻塞、最多等待 25 秒，超时或非零退出视为失败。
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
                    // 原子移动：多个进程同时首次启动时，仅一个能成功。
                    Files.move(generated, path, StandardCopyOption.ATOMIC_MOVE);
                // 目标已存在说明被并发进程抢先生成；只要它是普通文件就接受，否则继续抛出异常。
                } catch (FileAlreadyExistsException exception) {
                    if (!Files.isRegularFile(path)) throw exception;
                }
            } finally {
                // 收尾：结束残留子进程并删除临时文件与临时目录。
                if (process != null && process.isAlive()) process.destroyForcibly();
                Files.deleteIfExists(generated);
                Files.deleteIfExists(temporary);
            }
        }
        // 用固定口令从文件载入 PKCS12 keystore，交给 Tomcat 使用。
        return KeyStore.getInstance(path.toFile(), PASSWORD.toCharArray());
    }

    /**
     * 在 Tomcat 上追加 App 专用 HTTPS connector。
     * @param factory Tomcat 的 WebServerFactory，由 Spring Boot 在启动期回调。
     * 失败行为：port 为 0 时直接返回，不追加 connector；其余配置异常由容器在启动期抛出。
     * 边界：该 connector 与主 HTTP connector 并存，request.isSecure 与 getLocalPort 共同用于 AppSecurity.appConnector 的判定。
     */
    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        // 端口 0 表示禁用，直接返回，不添加任何 connector。
        if (port == 0) return;
        // 基于 Http11NioProtocol 新建独立 connector；端口、scheme 与 secure 三者共同构成 App 通道标识。
        Connector connector = new Connector(Http11NioProtocol.class.getName());
        connector.setPort(port);
        connector.setScheme("https");
        // setSecure(true) 使 request.isSecure() 为真，是 appConnector 判定与 CSRF 豁免成立的前提。
        connector.setSecure(true);
        var protocol = (Http11NioProtocol) connector.getProtocolHandler();
        // 在该 connector 上启用 SSL。
        protocol.setSSLEnabled(true);
        SSLHostConfig host = new SSLHostConfig();
        // 限定 TLS 协议：仅 TLSv1.2 与 TLSv1.3，禁用更旧的 SSL/TLS 版本。
        host.setProtocols("TLSv1.2,+TLSv1.3");
        // 证书类型与生成时的 EC 密钥一致，必须声明为 EC。
        var certificate = new SSLHostConfigCertificate(host, SSLHostConfigCertificate.Type.EC);
        // 直接把已载入的 KeyStore 交给 Tomcat，并指定别名与口令；别名、口令须与生成时一致。
        certificate.setCertificateKeystore(identity);
        certificate.setCertificateKeyAlias(ALIAS);
        certificate.setCertificateKeyPassword(PASSWORD);
        certificate.setCertificateKeystorePassword(PASSWORD);
        host.addCertificate(certificate);
        // 把 SSLHostConfig 绑定到协议处理器。
        protocol.addSslHostConfig(host);
        // 追加为附加 connector；端口 0 时上面的提前返回保证不会走到这里。
        factory.addAdditionalConnectors(connector);
    }

    /**
     * 返回 App HTTPS 端口；0 表示通道未启用。
     * @return 配置的端口号。
     */
    int port() {
        return port;
    }

    /**
     * 返回证书 SHA-256 指纹，供 DeviceController 写入配对二维码。
     * @return 十六进制指纹；通道未启用时为 null。
     * 边界：调用方 DeviceController.offer 已先检查 port 非 0，正常情况下不会拿到 null。
     */
    String fingerprint() {
        return fingerprint;
    }
}
