package com.paystream.gateway.auth;

import com.paystream.common.error.ErrorCode;
import com.paystream.gateway.config.RoutesConfig;
import com.paystream.gateway.edge.ExchangeAttributes;
import com.paystream.gateway.edge.Problems;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Step 4 of the pipeline: establish the caller's {@link Identity}.
 *
 * <ul>
 *   <li>Public route: ANONYMOUS (any credential sent is ignored and later replaced).
 *   <li>Protected route: {@code Bearer ps_...} is an API key; any other bearer token is treated as
 *       a user access token. Missing or invalid: 401. Can't check right now: 503.
 * </ul>
 *
 * The gateway only says <i>who</i> is calling. <i>What</i> they may do is decided by the service
 * (e.g. merchant-service refuses key management to API keys).
 */
public class AuthenticationFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -300;
    private static final Logger log = LoggerFactory.getLogger(AuthenticationFilter.class);

    private final ApiKeyAuthenticator apiKeys;
    private final UserTokenAuthenticator userTokens;

    public AuthenticationFilter(ApiKeyAuthenticator apiKeys, UserTokenAuthenticator userTokens) {
        this.apiKeys = apiKeys;
        this.userTokens = userTokens;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String clientIp = ExchangeAttributes.clientIp(exchange);
        if (route != null
                && RoutesConfig.PUBLIC.equals(route.getMetadata().get(RoutesConfig.ACCESS))) {
            return proceed(exchange, chain, Identity.anonymous(clientIp));
        }
        String token = bearerToken(exchange);
        if (token == null) {
            return unauthenticated(exchange);
        }
        Mono<Identity> identity =
                token.startsWith("ps_")
                        ? apiKeys.authenticate(token, clientIp)
                        : userTokens.authenticate(token, clientIp);
        // map to Optional first: chain.filter() completes empty, so a plain switchIfEmpty after
        // it would fire for every successful request too.
        return identity.map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(
                        AuthUnavailableException.class,
                        e -> {
                            log.warn(
                                    "Credential check unavailable for request {}: {}",
                                    ExchangeAttributes.requestId(exchange),
                                    e.getCause() == null ? e : e.getCause().toString());
                            return Mono.just(Optional.<Identity>empty())
                                    .doOnNext(x -> exchange.getAttributes().put(UNAVAILABLE, true));
                        })
                .flatMap(found -> {
                    if (found.isPresent()) {
                        return proceed(exchange, chain, found.get());
                    }
                    if (Boolean.TRUE.equals(exchange.getAttribute(UNAVAILABLE))) {
                        return Problems.write(
                                exchange,
                                ErrorCode.SERVICE_UNAVAILABLE,
                                "Credentials can't be verified right now. Retry shortly.");
                    }
                    return unauthenticated(exchange);
                });
    }

    private static final String UNAVAILABLE = "paystream.authUnavailable";

    private static Mono<Void> proceed(
            ServerWebExchange exchange, GatewayFilterChain chain, Identity identity) {
        exchange.getAttributes().put(ExchangeAttributes.IDENTITY, identity);
        return chain.filter(exchange);
    }

    private static Mono<Void> unauthenticated(ServerWebExchange exchange) {
        return Problems.write(
                exchange, ErrorCode.AUTHENTICATION_FAILED, "Missing or invalid credentials.");
    }

    private static String bearerToken(ServerWebExchange exchange) {
        String header = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7).strip();
        return token.isEmpty() || token.length() > 4096 ? null : token;
    }
}
