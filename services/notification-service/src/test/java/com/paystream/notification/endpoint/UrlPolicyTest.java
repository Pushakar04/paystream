package com.paystream.notification.endpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlPolicyTest {

    /** Fake DNS: no test depends on the real resolver. */
    static final Map<String, List<String>> DNS =
            Map.of(
                    "hooks.example.com", List.of("93.184.216.34"),
                    "internal.example.com", List.of("10.0.3.7"),
                    "mixed.example.com", List.of("93.184.216.34", "127.0.0.1"),
                    "metadata.example.com", List.of("169.254.169.254"),
                    "v6.example.com", List.of("2606:2800:220:1:248:1893:25c8:1946"),
                    "localhost", List.of("127.0.0.1"));

    static final AddressResolver FAKE =
            host -> {
                List<String> ips = DNS.get(host);
                if (ips == null) {
                    // IP literals resolve to themselves without DNS, like the system resolver
                    if (host.matches("[0-9.]+") || host.contains(":")) {
                        return List.of(InetAddress.getByName(host));
                    }
                    throw new UnknownHostException(host);
                }
                return ips.stream().map(UrlPolicyTest::ip).toList();
            };

    final UrlPolicy strict = new UrlPolicy(FAKE, false);
    final UrlPolicy local = new UrlPolicy(FAKE, true);

    @Test
    void aPublicHttpsUrlIsAccepted() {
        assertThat(strict.check("https://hooks.example.com/paystream?x=1", true))
                .isEqualTo("https://hooks.example.com/paystream?x=1");
        assertThat(strict.check("https://v6.example.com:8443/h", false)).isNotNull();
        assertThat(strict.check("https://93.184.216.34/h", true)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://hooks.example.com/h", // not https
                "ftp://hooks.example.com/h",
                "https://user:pw@hooks.example.com/h", // credentials
                "https://hooks.example.com/h#frag",
                "/relative/path",
                "https:///nohost",
                "not a url",
                "",
                "https://internal.example.com/h", // private
                "https://metadata.example.com/latest/meta-data", // cloud metadata
                "https://mixed.example.com/h", // one bad address is enough
                "https://unknown.example.com/h", // doesn't resolve
                "https://127.0.0.1/h",
                "https://10.1.2.3/h",
                "https://[::1]/h",
                "https://[::ffff:127.0.0.1]/h", // IPv4-mapped loopback
                "https://[fd00::1]/h",
                "https://[fe80::1]/h",
                "https://localhost/h"
            })
    void refusedUrls(String url) {
        assertRefused(() -> strict.check(url, false));
    }

    @Test
    void tooLongIsRefused() {
        String url = "https://hooks.example.com/" + "a".repeat(UrlPolicy.MAX_LENGTH);
        assertRefused(() -> strict.check(url, false));
    }

    @Test
    void privateAndUnresolvableHostsGetTheSameMessage() {
        // A different message would let an attacker probe which internal names exist.
        String internal = detail(() -> strict.check("https://internal.example.com/", false));
        String unknown = detail(() -> strict.check("https://unknown.example.com/", false));
        assertThat(internal).isEqualTo(unknown).isEqualTo(UrlPolicy.NOT_PUBLIC);
    }

    @Test
    void theLocalExceptionIsForTestModeOnly() {
        assertThat(local.check("http://localhost:9000/hooks", false)).isNotNull();
        assertThat(local.check("http://127.0.0.1:9000/hooks", false)).isNotNull();
        assertThat(local.check("http://host.docker.internal:9000/hooks", false)).isNotNull();
        // live mode: never, even with the switch on
        assertRefused(() -> local.check("http://localhost:9000/hooks", true));
        assertRefused(() -> local.check("https://localhost:9000/hooks", true));
        // other private hosts: still refused in test mode
        assertRefused(() -> local.check("http://10.0.0.5/hooks", false));
        assertRefused(() -> local.check("https://internal.example.com/", false));
        // the switch off: localhost refused in test mode too
        assertRefused(() -> strict.check("http://localhost:9000/hooks", false));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "0.0.0.0",
                "10.0.0.1",
                "100.64.0.1",
                "100.127.255.254",
                "127.0.0.1",
                "169.254.169.254",
                "172.16.0.1",
                "172.31.255.255",
                "192.0.0.8",
                "192.0.2.1",
                "192.168.1.1",
                "198.18.0.1",
                "198.19.255.1",
                "198.51.100.7",
                "203.0.113.9",
                "224.0.0.1",
                "239.255.255.250",
                "240.0.0.1",
                "255.255.255.255",
                "::",
                "::1",
                "::ffff:10.0.0.1",
                "::ffff:169.254.169.254",
                "::127.0.0.1",
                "64:ff9b::a00:1",
                "2002:a00:1::",
                "fc00::1",
                "fdff::1",
                "fe80::1",
                "febf::1",
                "fec0::1",
                "ff02::1",
                "2001::1",
                "2001:db8::1",
                "100::1"
            })
    void blockedAddresses(String address) {
        assertThat(UrlPolicy.isPublic(ip(address))).as(address).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "1.1.1.1",
                "8.8.8.8",
                "93.184.216.34",
                "100.63.255.255",
                "100.128.0.1",
                "172.15.255.255",
                "172.32.0.1",
                "192.169.0.1",
                "198.20.0.1",
                "223.255.255.254",
                "2606:4700:4700::1111",
                "2a00:1450:4001::200e",
                "::ffff:8.8.8.8",
                "64:ff9b::808:808",
                "2002:808:808::"
            })
    void publicAddresses(String address) {
        assertThat(UrlPolicy.isPublic(ip(address))).as(address).isTrue();
    }

    static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal); // a literal: no DNS lookup
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static void assertRefused(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOf(PaystreamException.class)
                .extracting(e -> ((PaystreamException) e).errorCode())
                .isEqualTo(ErrorCode.URL_NOT_ALLOWED);
    }

    private static String detail(Runnable call) {
        try {
            call.run();
        } catch (PaystreamException e) {
            return e.getMessage();
        }
        throw new AssertionError("not refused");
    }
}
