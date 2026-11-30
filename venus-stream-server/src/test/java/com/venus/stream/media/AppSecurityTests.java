package com.venus.stream.media;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AppSecurityTests {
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
        assertThat(AppSecurity.samePrivateSubnet((Inet4Address) InetAddress.getByName(local),
                (Inet4Address) InetAddress.getByName(remote), prefix)).isEqualTo(expected);
    }
}
