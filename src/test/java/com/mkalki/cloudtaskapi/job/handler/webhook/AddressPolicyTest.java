package com.mkalki.cloudtaskapi.job.handler.webhook;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.Inet6Address;
import java.net.InetAddress;

import static org.assertj.core.api.Assertions.assertThat;

/** Table-driven: every range the policy must refuse, and public addresses it must allow. */
class AddressPolicyTest {

    private final AddressPolicy strict = AddressPolicy.strict();
    private final AddressPolicy withLoopback = new AddressPolicy(true);

    @ParameterizedTest(name = "{1} ({0}) is blocked")
    @CsvSource({
            "loopback,127.0.0.1",
            "loopback high end,127.255.255.254",
            "unspecified,0.0.0.0",
            "this network,0.1.2.3",
            "private 10/8 start,10.0.0.0",
            "private 10/8 end,10.255.255.255",
            "private 172.16/12 start,172.16.0.1",
            "private 172.16/12 end,172.31.255.255",
            "private 192.168/16,192.168.1.1",
            "link-local,169.254.0.1",
            "cloud metadata,169.254.169.254",
            "carrier-grade NAT start,100.64.0.1",
            "carrier-grade NAT end,100.127.255.255",
            "IETF assignments,192.0.0.8",
            "documentation 1,192.0.2.10",
            "documentation 2,198.51.100.10",
            "documentation 3,203.0.113.10",
            "6to4 relay,192.88.99.1",
            "benchmarking start,198.18.0.1",
            "benchmarking end,198.19.255.255",
            "multicast start,224.0.0.1",
            "multicast end,239.255.255.255",
            "reserved,240.0.0.1",
            "broadcast,255.255.255.255",
            "IPv6 unspecified,::",
            "IPv6 loopback,::1",
            "IPv6 unique local fc00,fc00::1",
            "IPv6 unique local fd,fd12:3456:789a::1",
            "IPv6 link-local,fe80::1",
            "IPv6 multicast,ff02::1",
            "IPv6 NAT64,64:ff9b::a00:1",
            "IPv6 6to4,2002:c0a8:0101::1",
            "IPv6 Teredo,2001:0:4136:e378:8000:63bf:3fff:fdd2",
            "IPv6 documentation,2001:db8::1",
            "IPv6 documentation 3fff,3fff:0fff::1",
            "IPv4-mapped loopback,::ffff:127.0.0.1",
            "IPv4-mapped private,::ffff:10.0.0.1",
            "IPv4-mapped private hex form,::ffff:c0a8:0101",
            "IPv4-mapped metadata,::ffff:169.254.169.254",
            "IPv4-mapped metadata hex form,::ffff:a9fe:a9fe"
    })
    void blockedAddresses(String description, String literal) throws Exception {
        assertThat(strict.isAllowed(InetAddress.getByName(literal)))
                .as(description + " " + literal)
                .isFalse();
    }

    @ParameterizedTest(name = "{1} ({0}) is allowed")
    @CsvSource({
            "public DNS,8.8.8.8",
            "public DNS 2,1.1.1.1",
            "example.com,93.184.216.34",
            "just below 172.16/12,172.15.255.255",
            "just above 172.16/12,172.32.0.1",
            "just below CGNAT,100.63.255.255",
            "just above CGNAT,100.128.0.1",
            "just below link-local,169.253.255.255",
            "just above link-local,169.255.0.1",
            "just below 10/8,9.255.255.255",
            "just above 10/8,11.0.0.1",
            "just below multicast,223.255.255.254",
            "IPv6 Cloudflare,2606:4700:4700::1111",
            "IPv6 Google,2001:4860:4860::8888",
            "IPv4-mapped public,::ffff:8.8.8.8"
    })
    void publicAddressesAreAllowed(String description, String literal) throws Exception {
        assertThat(strict.isAllowed(InetAddress.getByName(literal)))
                .as(description + " " + literal)
                .isTrue();
    }

    @Test
    void anIPv6AddressKeptInMappedFormStillGetsTheIPv4Check() throws Exception {
        // Inet6Address.getByAddress keeps the 16 bytes as they are, unlike InetAddress.getByName.
        byte[] mappedPrivate = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 10, 0, 0, 1};
        byte[] mappedPublic = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, 8, 8, 8, 8};

        assertThat(strict.isAllowed(Inet6Address.getByAddress(null, mappedPrivate, 0))).isFalse();
        assertThat(strict.isAllowed(Inet6Address.getByAddress(null, mappedPublic, 0))).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "127.8.9.10", "::1", "::ffff:127.0.0.1"})
    void loopbackIsOnlyAllowedWhenTheTestSwitchIsOn(String literal) throws Exception {
        InetAddress address = InetAddress.getByName(literal);

        assertThat(strict.isAllowed(address)).isFalse();
        assertThat(withLoopback.isAllowed(address)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.1", "192.168.1.1", "169.254.169.254", "172.16.0.1", "100.64.0.1",
            "0.0.0.0", "fe80::1", "fc00::1", "::ffff:10.0.0.1"})
    void theLoopbackSwitchDoesNotOpenAnythingElse(String literal) throws Exception {
        assertThat(withLoopback.isAllowed(InetAddress.getByName(literal))).isFalse();
    }

    @Test
    void strictPolicyRefusesLoopback() throws Exception {
        assertThat(AddressPolicy.strict().isAllowed(InetAddress.getLoopbackAddress())).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "10.0.0.1", "169.254.169.254", "0.0.0.0", "100.64.0.1",
            "[::1]", "::1", "[::ffff:10.0.0.1]", "[fd00::1]", "[fe80::1]", "[::]",
            "127.1", "2130706433", "010.0.0.1", "1.2.3", "1.2.3.4.5", "999.1.1.1", "[not:an:address]"})
    void privateLiteralsAreRecognisedAsBlockedHostText(String host) {
        assertThat(strict.isBlockedLiteral(host)).as(host).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.8.8.8", "[2606:4700:4700::1111]", "example.com", "localhost", "my-host.internal"})
    void publicLiteralsAndHostNamesAreNotBlockedAsLiterals(String host) {
        // Names are judged later, when they are resolved.
        assertThat(strict.isBlockedLiteral(host)).as(host).isFalse();
    }

    @Test
    void loopbackLiteralIsOnlyAllowedWithTheTestSwitch() {
        assertThat(withLoopback.isBlockedLiteral("127.0.0.1")).isFalse();
        assertThat(withLoopback.isBlockedLiteral("[::1]")).isFalse();
        assertThat(withLoopback.isBlockedLiteral("10.0.0.1")).isTrue();
    }
}
