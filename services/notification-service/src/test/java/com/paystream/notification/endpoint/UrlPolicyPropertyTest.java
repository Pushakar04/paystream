package com.paystream.notification.endpoint;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * Any address inside a blocked IPv4 range is refused, in each form it can take on the wire: the
 * plain IPv4 address, IPv4-mapped IPv6 ({@code ::ffff:a.b.c.d}), NAT64 and 6to4. A hand-written
 * list of examples (UrlPolicyTest) checks the edges; this checks everything in between.
 */
class UrlPolicyPropertyTest {

    /** Blocked IPv4 ranges: base address and prefix length. */
    static final long[][] BLOCKED = {
        {ipv4(0, 0, 0, 0), 8},
        {ipv4(10, 0, 0, 0), 8},
        {ipv4(100, 64, 0, 0), 10},
        {ipv4(127, 0, 0, 0), 8},
        {ipv4(169, 254, 0, 0), 16},
        {ipv4(172, 16, 0, 0), 12},
        {ipv4(192, 0, 0, 0), 24},
        {ipv4(192, 0, 2, 0), 24},
        {ipv4(192, 168, 0, 0), 16},
        {ipv4(198, 18, 0, 0), 15},
        {ipv4(198, 51, 100, 0), 24},
        {ipv4(203, 0, 113, 0), 24},
        {ipv4(224, 0, 0, 0), 3}, // 224/4 multicast + 240/4 reserved
    };

    @Property(tries = 2000)
    void everyFormOfABlockedAddressIsRefused(@ForAll("blockedV4") byte[] v4)
            throws UnknownHostException {
        assertThat(UrlPolicy.isPublic(InetAddress.getByAddress(v4))).isFalse();
        assertThat(UrlPolicy.isPublic(v6(mapped(v4)))).isFalse();
        assertThat(UrlPolicy.isPublic(v6(nat64(v4)))).isFalse();
        assertThat(UrlPolicy.isPublic(v6(sixToFour(v4)))).isFalse();
    }

    @Property(tries = 1000)
    void ulaAndLinkLocalV6AreRefused(@ForAll("v6InBlockedPrefix") byte[] v6)
            throws UnknownHostException {
        assertThat(UrlPolicy.isPublic(v6(v6))).isFalse();
    }

    @Property(tries = 1000)
    void anAddressOutsideEveryRangeIsPublicInEveryForm(@ForAll("anyV4") byte[] v4)
            throws UnknownHostException {
        boolean blocked = false;
        long value = toLong(v4);
        for (long[] range : BLOCKED) {
            blocked |= inRange(value, range[0], (int) range[1]);
        }
        boolean expected = !blocked && !isOtherSpecial(v4);
        assertThat(UrlPolicy.isPublic(InetAddress.getByAddress(v4))).isEqualTo(expected);
        assertThat(UrlPolicy.isPublic(v6(mapped(v4)))).isEqualTo(expected);
    }

    @Provide
    Arbitrary<byte[]> blockedV4() {
        return Combinators.combine(
                        Arbitraries.of(BLOCKED), Arbitraries.longs().between(0, 0xffffffffL))
                .as((range, random) -> {
                    int prefix = (int) range[1];
                    long hostMask = prefix == 0 ? 0xffffffffL : (1L << (32 - prefix)) - 1;
                    return toBytes(range[0] | (random & hostMask));
                });
    }

    @Provide
    Arbitrary<byte[]> anyV4() {
        return Arbitraries.longs().between(0, 0xffffffffL).map(UrlPolicyPropertyTest::toBytes);
    }

    @Provide
    Arbitrary<byte[]> v6InBlockedPrefix() {
        return Combinators.combine(
                        Arbitraries.of(0xfc, 0xfd, 0xfe, 0xff),
                        Arbitraries.bytes().array(byte[].class).ofSize(16))
                .as((first, random) -> {
                    byte[] b = random.clone();
                    b[0] = (byte) (int) first;
                    if (first == 0xfe) {
                        b[1] = (byte) (0x80 | (b[1] & 0x7f)); // fe80::/10 or fec0::/10
                    }
                    return b;
                });
    }

    /** 192.88.99/24 (6to4 relay): blocked by the policy, not in BLOCKED above. */
    private static boolean isOtherSpecial(byte[] b) {
        return (b[0] & 0xff) == 192 && (b[1] & 0xff) == 88 && (b[2] & 0xff) == 99;
    }

    private static InetAddress v6(byte[] sixteen) throws UnknownHostException {
        // Inet6Address keeps the IPv6 form; InetAddress.getByAddress would turn a mapped
        // address back into an Inet4Address and the test would not cover the IPv6 branch.
        return Inet6Address.getByAddress(null, sixteen, (NetworkInterface) null);
    }

    private static byte[] mapped(byte[] v4) {
        byte[] b = new byte[16];
        b[10] = (byte) 0xff;
        b[11] = (byte) 0xff;
        System.arraycopy(v4, 0, b, 12, 4);
        return b;
    }

    private static byte[] nat64(byte[] v4) {
        byte[] b = new byte[16];
        b[1] = 0x64;
        b[2] = (byte) 0xff;
        b[3] = (byte) 0x9b;
        System.arraycopy(v4, 0, b, 12, 4);
        return b;
    }

    private static byte[] sixToFour(byte[] v4) {
        byte[] b = new byte[16];
        b[0] = 0x20;
        b[1] = 0x02;
        System.arraycopy(v4, 0, b, 2, 4);
        return b;
    }

    private static boolean inRange(long value, long base, int prefix) {
        long mask = (0xffffffffL << (32 - prefix)) & 0xffffffffL;
        return (value & mask) == (base & mask);
    }

    private static long ipv4(int a, int b, int c, int d) {
        return ((long) a << 24) | (b << 16) | (c << 8) | d;
    }

    private static long toLong(byte[] b) {
        return ((b[0] & 0xffL) << 24)
                | ((b[1] & 0xff) << 16)
                | ((b[2] & 0xff) << 8)
                | (b[3] & 0xff);
    }

    private static byte[] toBytes(long v) {
        return new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }
}
