package com.paystream.notification.endpoint;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Which URLs may receive webhooks (design §2.7, P10-7): the SSRF defence.
 *
 * <p>Two checks. {@link #check} at registration: the URL's syntax, then every address its host
 * resolves to. {@link #isPublic} alone at connect time (10b), inside the HTTP client's DNS
 * resolver, because DNS can answer differently a minute later (rebinding).
 *
 * <p>The rejection message is the same whether the host doesn't resolve or resolves to a private
 * address: a different message would tell an attacker which internal host names exist.
 */
public final class UrlPolicy {

    static final int MAX_LENGTH = 2048;
    static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "host.docker.internal");
    static final String NOT_PUBLIC =
            "The URL's host must resolve to public internet addresses only.";

    private final AddressResolver resolver;
    private final boolean allowInsecureLocalUrls;

    public UrlPolicy(AddressResolver resolver, boolean allowInsecureLocalUrls) {
        this.resolver = resolver;
        this.allowInsecureLocalUrls = allowInsecureLocalUrls;
    }

    /**
     * @param livemode the endpoint's mode: the local exception is for test mode only
     * @return the URL, unchanged
     * @throws PaystreamException 422 {@code url_not_allowed}
     */
    public String check(String url, boolean livemode) {
        URI uri = parse(url);
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (localException(host, livemode)) {
            if (!scheme.equals("https") && !scheme.equals("http")) {
                throw refused("Only http(s) URLs are allowed.");
            }
            return url; // the local sample receiver (design §2.7); never in live mode
        }
        if (!scheme.equals("https")) {
            throw refused("Webhook URLs must use https.");
        }
        List<InetAddress> addresses;
        try {
            addresses = resolver.resolve(stripBrackets(host));
        } catch (UnknownHostException e) {
            throw refused(NOT_PUBLIC);
        }
        if (addresses.isEmpty() || !addresses.stream().allMatch(UrlPolicy::isPublic)) {
            throw refused(NOT_PUBLIC);
        }
        return url;
    }

    /**
     * May this host use the local exception (design §2.7)? Only when the switch is on, only for a
     * test-mode endpoint, only for the three local names. The delivery client asks the same.
     */
    public boolean localException(String host, boolean livemode) {
        return allowInsecureLocalUrls
                && !livemode
                && host != null
                && LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT));
    }

    private static URI parse(String url) {
        if (url == null || url.isBlank()) {
            throw refused("A URL is required.");
        }
        if (url.length() > MAX_LENGTH) {
            throw refused("The URL is longer than " + MAX_LENGTH + " characters.");
        }
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw refused("The URL is malformed.");
        }
        if (!uri.isAbsolute() || uri.getScheme() == null || uri.getHost() == null) {
            throw refused("The URL must be absolute, with a host.");
        }
        if (uri.getRawUserInfo() != null) {
            throw refused("The URL must not contain credentials (user:password@).");
        }
        if (uri.getRawFragment() != null) {
            throw refused("The URL must not contain a fragment (#).");
        }
        return uri;
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
    }

    private static PaystreamException refused(String detail) {
        return new PaystreamException(ErrorCode.URL_NOT_ALLOWED, detail);
    }

    /**
     * Is this an address on the public internet? False for loopback, private, link-local (incl.
     * cloud metadata 169.254.169.254), CGNAT, unspecified, multicast, broadcast, reserved and
     * documentation ranges, IPv6 ULA / link-local / site-local, and for IPv6 forms that embed an
     * IPv4 address (mapped, compatible, NAT64, 6to4) when the embedded address isn't public.
     */
    public static boolean isPublic(InetAddress address) {
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            return isPublicV4(b);
        }
        if (address instanceof Inet6Address) {
            return isPublicV6(b);
        }
        return false;
    }

    static boolean isPublicV4(byte[] b) {
        int a0 = b[0] & 0xff;
        int a1 = b[1] & 0xff;
        int a2 = b[2] & 0xff;
        return !(a0 == 0 // "this network", incl. 0.0.0.0
                || a0 == 10
                || (a0 == 100 && (a1 & 0xc0) == 64) // CGNAT 100.64/10
                || a0 == 127
                || (a0 == 169 && a1 == 254) // link-local, cloud metadata
                || (a0 == 172 && (a1 & 0xf0) == 16)
                || (a0 == 192 && a1 == 0 && a2 == 0) // IETF protocol assignments
                || (a0 == 192 && a1 == 0 && a2 == 2) // TEST-NET-1
                || (a0 == 192 && a1 == 88 && a2 == 99) // 6to4 relay anycast
                || (a0 == 192 && a1 == 168)
                || (a0 == 198 && (a1 & 0xfe) == 18) // benchmarking 198.18/15
                || (a0 == 198 && a1 == 51 && a2 == 100) // TEST-NET-2
                || (a0 == 203 && a1 == 0 && a2 == 113) // TEST-NET-3
                || a0 >= 224); // multicast 224/4, reserved 240/4, broadcast
    }

    static boolean isPublicV6(byte[] b) {
        if (prefixZero(b, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
            return isPublicV4(tail4(b)); // IPv4-mapped ::ffff:a.b.c.d
        }
        if (prefixZero(b, 12)) {
            return false; // ::, ::1 and the deprecated IPv4-compatible ::a.b.c.d
        }
        int h0 = b[0] & 0xff;
        int h1 = b[1] & 0xff;
        if (h0 == 0x00 && h1 == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
            return isPublicV4(tail4(b)); // NAT64 64:ff9b::/96
        }
        if (h0 == 0x20 && h1 == 0x02) {
            return isPublicV4(new byte[] {b[2], b[3], b[4], b[5]}); // 6to4 2002::/16
        }
        return !((h0 & 0xfe) == 0xfc // ULA fc00::/7
                || (h0 == 0xfe && (h1 & 0xc0) == 0x80) // link-local fe80::/10
                || (h0 == 0xfe && (h1 & 0xc0) == 0xc0) // site-local fec0::/10 (deprecated)
                || h0 == 0xff // multicast
                || (h0 == 0x20 && h1 == 0x01 && b[2] == 0 && b[3] == 0) // Teredo 2001::/32
                || (h0 == 0x20 && h1 == 0x01 && (b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8)
                || (h0 == 0x01
                        && h1 == 0x00
                        && b[2] == 0
                        && b[3] == 0
                        && b[4] == 0
                        && b[5] == 0
                        && b[6] == 0
                        && b[7] == 0)); // discard-only 100::/64
    }

    private static boolean prefixZero(byte[] b, int n) {
        for (int i = 0; i < n; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] tail4(byte[] b) {
        return new byte[] {b[12], b[13], b[14], b[15]};
    }
}
