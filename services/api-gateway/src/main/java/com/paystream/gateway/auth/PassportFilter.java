package com.paystream.gateway.auth;

import com.paystream.gateway.edge.ExchangeAttributes;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Step 6: replace whatever {@code Authorization} the client sent with a passport. From here on, the
 * raw API key or user token never leaves the gateway: services can't log what they never see.
 */
public class PassportFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -100;

    private final PassportMinter minter;

    public PassportFilter(PassportMinter minter) {
        this.minter = minter;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Identity identity = exchange.getAttribute(ExchangeAttributes.IDENTITY);
        if (identity == null) { // unreachable: AuthenticationFilter rejects or sets one
            return Mono.error(new IllegalStateException("No identity for routed request"));
        }
        String passport = minter.mint(identity, ExchangeAttributes.requestId(exchange));
        return chain.filter(
                exchange.mutate().request(r -> r.headers(h -> h.setBearerAuth(passport))).build());
    }
}
