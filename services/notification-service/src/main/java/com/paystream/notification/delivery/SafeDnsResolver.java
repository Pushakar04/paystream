package com.paystream.notification.delivery;

import com.paystream.notification.endpoint.AddressResolver;
import com.paystream.notification.endpoint.UrlPolicy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.apache.hc.client5.http.DnsResolver;

/**
 * The SSRF check at connect time (design §2.7, P10-8). HttpClient calls this for every new
 * connection, and connects only to what it returns, so <b>the address checked is the address
 * connected to</b>: DNS that answered a public address at registration and answers {@code
 * 169.254.169.254} now (rebinding) is refused here, before any connection.
 *
 * <p>All addresses must be public, not just one: otherwise the client could fall back to the
 * private one after the public one fails.
 */
public final class SafeDnsResolver implements DnsResolver {

    /** The host resolved to an address webhooks must never reach. Not retried by DNS fallback. */
    public static final class BlockedAddressException extends UnknownHostException {
        public BlockedAddressException(String host) {
            super(host + " resolves to a non-public address");
        }
    }

    private final AddressResolver resolver;
    private final boolean localOnly;

    /**
     * @param localOnly the local-exception client: resolves only {@code localhost}-style names,
     *     without the check; anything else is refused (it must use the strict client)
     */
    public SafeDnsResolver(AddressResolver resolver, boolean localOnly) {
        this.resolver = resolver;
        this.localOnly = localOnly;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        List<InetAddress> addresses = resolver.resolve(host);
        if (addresses.isEmpty()) {
            throw new UnknownHostException(host);
        }
        if (localOnly) {
            if (addresses.stream().anyMatch(a -> !a.isLoopbackAddress())
                    && !host.equalsIgnoreCase("host.docker.internal")) {
                throw new BlockedAddressException(host);
            }
        } else if (!addresses.stream().allMatch(UrlPolicy::isPublic)) {
            throw new BlockedAddressException(host);
        }
        return addresses.toArray(InetAddress[]::new);
    }

    @Override
    public List<InetSocketAddress> resolve(String host, int port) throws UnknownHostException {
        List<InetSocketAddress> out = new ArrayList<>();
        for (InetAddress a : resolve(host)) {
            out.add(new InetSocketAddress(a, port));
        }
        return out;
    }

    @Override
    public String resolveCanonicalHostname(String host) {
        return host; // never a reverse lookup: the name the merchant registered is what we check
    }
}
