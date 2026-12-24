package dev.conduit.server.webhook;

import dev.conduit.server.webhook.NetworkRules.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 出站地址规则：各类禁止网段、放行的内网、放行也打不开的本机与链路本地。 */
class NetworkRulesTest {

    static WebhookProperties props(String... allowed) {
        return new WebhookProperties(List.of(allowed), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofDays(30), false);
    }

    private static Verdict check(String ip, String... allowed) throws Exception {
        return new NetworkRules(props(allowed)).check(InetAddress.getByName(ip));
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.9.9.9", "0.0.0.0", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1",
            "169.254.169.254", "100.64.0.1", "198.18.0.1", "192.0.2.1", "224.0.0.1", "255.255.255.255", "::1", "::",
            "fe80::1", "fc00::1", "fd12::1", "ff02::1", "::ffff:10.0.0.1", "::ffff:127.0.0.1", "::10.0.0.1",
            "64:ff9b::a00:1", "2002:a00:1::", "2001:0:1::1", "2001:db8::1", "2130706433"})
    void blockedByDefault(String ip) throws Exception {
        assertThat(check(ip)).isEqualTo(Verdict.BLOCKED);
    }

    @Test
    void metadataAddressesStayBlockedEvenWhenAllowed() throws Exception {
        assertThat(check("100.100.100.200", "100.64.0.0/10")).isEqualTo(Verdict.BLOCKED);
        assertThat(check("fd00:ec2::254", "fd00::/8")).isEqualTo(Verdict.BLOCKED);
        assertThat(check("168.63.129.16")).isEqualTo(Verdict.BLOCKED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "172.32.0.1", "100.128.0.1", "2606:4700::1111"})
    void publicAddresses(String ip) throws Exception {
        assertThat(check(ip)).isEqualTo(Verdict.PUBLIC);
    }

    @Test
    void allowListOpensPrivateButNeverLocal() throws Exception {
        assertThat(check("10.1.2.3", "10.1.0.0/16")).isEqualTo(Verdict.ALLOWED);
        assertThat(check("10.2.0.1", "10.1.0.0/16")).isEqualTo(Verdict.BLOCKED);
        assertThat(check("10.0.0.8", "10.0.0.8")).isEqualTo(Verdict.ALLOWED);
        assertThat(check("fd12::1", "fd00::/8")).isEqualTo(Verdict.ALLOWED);
        for (String ip : List.of("127.0.0.1", "169.254.169.254", "::1", "fe80::1", "0.0.0.0")) {
            assertThat(check(ip, "0.0.0.0/0", "::/0")).as(ip).isEqualTo(Verdict.BLOCKED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.0/33", "example.com/24", "10.0.0.0/x", "10.0.0/8/8", "abc"})
    void badNetworkFailsStartup(String text) {
        assertThatThrownBy(() -> new NetworkRules(props(text))).isInstanceOf(IllegalArgumentException.class);
    }
}
