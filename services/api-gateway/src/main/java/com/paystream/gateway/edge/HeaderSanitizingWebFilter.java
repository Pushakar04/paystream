package com.paystream.gateway.edge;

import java.util.List;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Removes request headers a client could use to impersonate the platform.
 *
 * <ul>
 *   <li>{@code X-Paystream-*}: reserved for internal use. If a future service ever reads one, it
 *       must not be client-controlled.
 *   <li>{@code X-Forwarded-*}, {@code Forwarded}, {@code X-Real-IP}: a client sending {@code
 *       X-Forwarded-For: 10.0.0.1} must not be able to fake its IP. The gateway adds its own
 *       forwarding headers afterwards, and the IP services trust is the signed passport claim.
 * </ul>
 */
@Component
public class HeaderSanitizingWebFilter implements WebFilter, Ordered {

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        List<String> spoofable =
                exchange.getRequest().getHeaders().headerNames().stream()
                        .filter(HeaderSanitizingWebFilter::isSpoofable)
                        .toList();
        if (spoofable.isEmpty()) {
            return chain.filter(exchange);
        }
        return chain.filter(
                exchange.mutate()
                        .request(r -> r.headers(h -> spoofable.forEach(h::remove)))
                        .build());
    }

    static boolean isSpoofable(String headerName) {
        String h = headerName.toLowerCase(Locale.ROOT);
        return h.startsWith("x-paystream-")
                || h.startsWith("x-forwarded-")
                || h.equals("forwarded")
                || h.equals("x-real-ip");
    }
}
