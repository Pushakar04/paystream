package com.paystream.notification.endpoint;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

/**
 * Host name → addresses. A port so that tests don't depend on real DNS; production uses the system
 * resolver. In 10b the HTTP client's DNS resolver goes through the same {@link UrlPolicy} check, so
 * the address checked is the address connected to (design §2.7).
 */
@FunctionalInterface
public interface AddressResolver {

    List<InetAddress> resolve(String host) throws UnknownHostException;

    static AddressResolver system() {
        return host -> List.of(InetAddress.getAllByName(host));
    }
}
