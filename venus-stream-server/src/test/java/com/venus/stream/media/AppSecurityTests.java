package com.venus.stream.media;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AppSecurity 私有子网判定的参数化单元测试：验收「仅允许明文 HTTP 的已连接私有子网」边界。
 *
 * <p>【验收层级】纯单元测试：不启动 Spring 容器、不发真实 HTTP、不连数据库，直接调用
 * AppSecurity.samePrivateSubnet(Inet4Address, Inet4Address, int)。不使用 @MockitoBean、
 * @DynamicPropertySource 或 @TempDir 等测试替身/环境，被测方法是无外部依赖的纯函数。
 *
 * <p>【为什么这样测】samePrivateSubnet 靠位运算比较 IPv4 前缀，边界极易出错：prefix=0 会因 Java
 * int 移位按 32 取模而误判、prefix>32 为负移、非 RFC1918 地址、/1 把回环排除、100.64 CGNAT
 * 不算私网。用 @CsvSource 把「本地地址、对端地址、前缀、期望」一次性列全，覆盖同/异子网、/24、
 * /20、/32、/1、/0 以及 CGNAT 与回环，锁住准入判定的正确性，避免越权放行明文 HTTP。
 */
class AppSecurityTests {
    /**
     * 验收参数化边界：给定本地/对端 IPv4 与前缀长度，samePrivateSubnet 结果须与 expected 一致。
     * 前置：两个地址经 InetAddress.getByName 解析为 Inet4Address，仅做本地解析、不依赖网络。
     * 断言意图：同子网（192.168.42.x/24、172.20.x/20、10.0.0.8/32 自比较）为 true；跨子网、
     * 前缀 0、/1 下的回环、100.64 CGNAT（非 site-local）均须为 false，确认非法/越界前缀与
     * 非私网地址都被保守拒绝。
     * @param local 本机地址字符串
     * @param remote 对端地址字符串
     * @param prefix 子网前缀长度（1..32 之外应判 false）
     * @param expected 期望的判定结果
     * @throws UnknownHostException 地址字面量无法解析时抛出
     */
    @ParameterizedTest
    @CsvSource({
            "192.168.42.10, 192.168.42.25, 24, true",
            "192.168.42.10, 192.168.43.25, 24, false",
            "172.20.15.10, 172.20.7.8, 20, true",
            "172.20.15.10, 172.20.16.8, 20, false",
            "10.0.0.8, 10.0.0.8, 32, true",
            "10.0.0.8, 10.0.0.9, 32, false",
            "100.64.2.8, 100.64.2.9, 24, false",
            "192.168.42.10, 127.0.0.1, 1, false",
            "10.0.0.8, 10.0.0.9, 0, false"
    })
    void limitsPlainHttpToTheConnectedPrivateSubnet(String local, String remote, int prefix, boolean expected)
            throws UnknownHostException {
        // 直接把 9 组边界压到被测纯函数上断言结果，无容器与网络开销。
        assertThat(AppSecurity.samePrivateSubnet((Inet4Address) InetAddress.getByName(local),
                (Inet4Address) InetAddress.getByName(remote), prefix)).isEqualTo(expected);
    }
}
