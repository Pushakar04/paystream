package com.paystream.gateway.edge;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * First thing on every request: give it a request id, echoed to the client and forwarded to the
 * service, so one id follows the request end to end. Same rules as the servlet {@code
 * RequestIdFilter}: a well-formed incoming id is kept, anything else is replaced.
 */
@Component
public class RequestIdWebFilter implements WebFilter, Ordered {

    public static final String HEADER = "X-Request-Id";
    private static final Pattern VALID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String incoming = exchange.getRequest().getHeaders().getFirst(HEADER);
        String requestId =
                incoming != null && VALID.matcher(incoming).matches()
                        ? incoming
                        : PublicIds.newId(IdPrefix.REQUEST);
        exchange.getAttributes().put(ExchangeAttributes.REQUEST_ID, requestId);
        exchange.getResponse().getHeaders().set(HEADER, requestId);
        ServerWebExchange mutated =
                exchange.mutate().request(r -> r.headers(h -> h.set(HEADER, requestId))).build();
        return chain.filter(mutated);
    }
}
