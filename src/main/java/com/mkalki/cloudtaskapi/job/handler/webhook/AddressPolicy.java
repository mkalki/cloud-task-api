package com.mkalki.cloudtaskapi.job.handler.webhook;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Decides whether the webhook handler may connect to an IP address (SSRF protection).
 *
 * <p>The rule is "public internet only". Everything else is refused: loopback, private ranges,
 * link-local (including the cloud metadata address 169.254.169.254), carrier-grade NAT, multicast,
 * the unspecified address, documentation and benchmark ranges, and IPv6 forms that can carry an
 * IPv4 address to a private host (IPv4-mapped, NAT64, 6to4, Teredo).
 *
 * <p>Pure class: no DNS, no I/O. It looks at address bytes only, so a literal such as
 * {@code ::ffff:10.0.0.1} cannot hide a private IPv4 address.
 */
public class AddressPolicy {

    private final boolean allowLoopback;

    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])";
    private static final String DOTTED_QUAD = OCTET + "\\." + OCTET + "\\." + OCTET + "\\." + OCTET;

    /**
     * @param allowLoopback true only in tests, so a local test server can be called.
     *                      Everything else stays blocked, even when this is true.
     */
    public AddressPolicy(boolean allowLoopback) {
        this.allowLoopback = allowLoopback;
    }

    /** The production policy: nothing but public addresses. */
    public static AddressPolicy strict() {
        return new AddressPolicy(false);
    }

    public boolean isAllowed(InetAddress address) {
        byte[] bytes = address.getAddress();

        if (bytes.length == 4) {
            return isAllowedV4(bytes);
        }
        if (bytes.length == 16) {
            // Java usually turns ::ffff:a.b.c.d into an Inet4Address already. This also covers
            // an Inet6Address that was built from raw bytes and still has the mapped form.
            if (address instanceof Inet6Address && isV4Mapped(bytes)) {
                return isAllowedV4(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
            }
            return isAllowedV6(bytes);
        }
        return false;
    }

    /**
     * True when the host text is an IP address (dotted IPv4, or IPv6 with or without brackets) that this
     * policy refuses. Host names return false: they are judged when they are resolved
     * ({@link ValidatingDnsResolver}). Nothing here does a DNS lookup: only a strict dotted quad
     * (each part 0 to 255, no leading zeros) or text containing a colon is passed to
     * {@link InetAddress#getByName}, and both are parsed as literals. Other digits-and-dots text such as
     * "127.1", "2130706433", "010.0.0.1" or "999.1.1.1" is ambiguous (tools read it differently), so it
     * counts as blocked.
     */
    public boolean isBlockedLiteral(String host) {
        String text = host;
        if (text.length() > 2 && text.startsWith("[") && text.endsWith("]")) {
            text = text.substring(1, text.length() - 1);
        }
        boolean looksLikeIPv6 = text.indexOf(':') >= 0;
        boolean onlyDigitsAndDots = text.matches("[0-9.]+");
        if (!looksLikeIPv6 && !onlyDigitsAndDots) {
            return false;
        }
        if (!looksLikeIPv6 && !text.matches(DOTTED_QUAD)) {
            return true;
        }
        if (looksLikeIPv6 && !text.matches("[0-9A-Fa-f:.]+")) {
            return true;
        }
        // Brackets make Java parse the text as an IPv6 literal only. Without them, text that fails to
        // parse would be sent to DNS as a host name.
        String literal = looksLikeIPv6 ? "[" + text + "]" : text;
        try {
            return !isAllowed(InetAddress.getByName(literal));
        } catch (UnknownHostException e) {
            return true;
        }
    }

    private boolean isAllowedV4(byte[] b) {
        long ip = ((b[0] & 0xFFL) << 24) | ((b[1] & 0xFFL) << 16) | ((b[2] & 0xFFL) << 8) | (b[3] & 0xFFL);

        if (inCidr(ip, 127, 0, 0, 0, 8)) {
            return allowLoopback;
        }
        return !(inCidr(ip, 0, 0, 0, 0, 8)            // "this network", includes 0.0.0.0
                || inCidr(ip, 10, 0, 0, 0, 8)          // private
                || inCidr(ip, 100, 64, 0, 0, 10)       // carrier-grade NAT
                || inCidr(ip, 169, 254, 0, 0, 16)      // link-local, includes the metadata address
                || inCidr(ip, 172, 16, 0, 0, 12)       // private
                || inCidr(ip, 192, 0, 0, 0, 24)        // IETF protocol assignments
                || inCidr(ip, 192, 0, 2, 0, 24)        // documentation
                || inCidr(ip, 192, 88, 99, 0, 24)      // 6to4 relay anycast
                || inCidr(ip, 192, 168, 0, 0, 16)      // private
                || inCidr(ip, 198, 18, 0, 0, 15)       // benchmarking
                || inCidr(ip, 198, 51, 100, 0, 24)     // documentation
                || inCidr(ip, 203, 0, 113, 0, 24)      // documentation
                || inCidr(ip, 224, 0, 0, 0, 4)         // multicast
                || inCidr(ip, 240, 0, 0, 0, 4));       // reserved, includes 255.255.255.255
    }

    /**
     * Allows only global unicast 2000::/3, minus the ranges that embed an IPv4 address or are
     * reserved. That already refuses ::, ::1, fc00::/7, fe80::/10, ff00::/8 and 64:ff9b::/96.
     */
    private boolean isAllowedV6(byte[] b) {
        boolean loopback = isV6Loopback(b);
        if (loopback) {
            return allowLoopback;
        }
        if ((b[0] & 0xE0) != 0x20) {
            return false;
        }
        int first16 = ((b[0] & 0xFF) << 8) | (b[1] & 0xFF);
        int second16 = ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);

        if (first16 == 0x2002) {
            return false;                                  // 6to4, embeds an IPv4 address
        }
        if (first16 == 0x2001 && second16 == 0x0000) {
            return false;                                  // Teredo
        }
        if (first16 == 0x2001 && second16 == 0x0DB8) {
            return false;                                  // documentation
        }
        if (first16 == 0x3FFF && (b[2] & 0xF0) == 0) {
            return false;                                  // documentation 3fff::/20
        }
        return true;
    }

    private static boolean isV6Loopback(byte[] b) {
        for (int i = 0; i < 15; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return b[15] == 1;
    }

    private static boolean isV4Mapped(byte[] b) {
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
    }

    private static boolean inCidr(long ip, int a, int b, int c, int d, int prefixLength) {
        long network = ((long) a << 24) | ((long) b << 16) | ((long) c << 8) | d;
        long mask = (0xFFFFFFFFL << (32 - prefixLength)) & 0xFFFFFFFFL;
        return (ip & mask) == (network & mask);
    }
}
