package com.paystream.gateway.edge;

import java.net.InetSocketAddress;
import org.springframework.web.server.ServerWebExchange;

/** Values passed between the gateway's filters for one request. */
public final class ExchangeAttributes {

    public static final String REQUEST_ID = "paystream.requestId";
    public static final String IDENTITY = "paystream.identity";

    private ExchangeAttributes() {}

    public static String requestId(ServerWebExchange exchange) {
        return exchange.getAttribute(REQUEST_ID);
    }

    /**
     * The TCP peer. Correct while clients connect to the gateway directly (Compose, a single EC2
     * host). Behind a load balancer this becomes the LB's address; trusting a forwarded header from
     * known proxies is decided with the Phase 17 deployment.
     */
    public static String clientIp(ServerWebExchange exchange) {
        InetSocketAddress remote = exchange.getRequest().getRemoteAddress();
        return remote == null || remote.getAddress() == null
                ? "unknown"
                : remote.getAddress().getHostAddress();
    }
}
