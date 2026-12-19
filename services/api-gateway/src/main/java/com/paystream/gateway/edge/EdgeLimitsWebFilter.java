package com.paystream.gateway.edge;

import com.paystream.common.error.ErrorCode;
import java.util.List;
import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The edge's own limits and response headers (Phase 13 §2.10, G7, P13-11).
 *
 * <ul>
 *   <li><b>Headers on every response</b>, success or error, the gateway's own or a service's:
 *       {@code X-Content-Type-Options: nosniff}, {@code Referrer-Policy: no-referrer} and {@code
 *       Cache-Control: no-store} (responses carry merchant data and, once, a new API key or webhook
 *       secret: no browser or proxy may keep a copy). The one exception is {@code /.well-known/},
 *       public keys that may be cached. Set just before the response is committed, so a service's
 *       own {@code Cache-Control} can't weaken it.
 *   <li><b>Request headers ≤ 16 KB</b> → 431 {@code REQUEST_HEADERS_TOO_LARGE}. Netty's own limit
 *       is set higher ({@code server.max-http-request-header-size}), so this filter, and its
 *       problem+json answer, is what a client normally sees; above Netty's limit the connection is
 *       refused before any code runs.
 *   <li><b>Bodies ≤ 1 MB</b> → 413 {@code PAYLOAD_TOO_LARGE}: at once from {@code Content-Length},
 *       or while reading a chunked body, as soon as it passes the limit (the body is never buffered
 *       whole here).
 * </ul>
 *
 * <p>Runs right after the request id is assigned, before authentication: an oversized request costs
 * no Redis or merchant-service call.
 */
@Component
public class EdgeLimitsWebFilter implements WebFilter, Ordered {

    public static final int MAX_HEADER_BYTES = 16 * 1024;
    public static final long MAX_BODY_BYTES = 1024 * 1024;

    static final Map<String, String> SECURITY_HEADERS =
            Map.of(
                    "X-Content-Type-Options", "nosniff",
                    "Referrer-Policy", "no-referrer");

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 2; // after RequestIdWebFilter and the sanitizer
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        boolean cacheable = exchange.getRequest().getPath().value().startsWith("/.well-known/");
        exchange.getResponse()
                .beforeCommit(() -> {
                    HttpHeaders h = exchange.getResponse().getHeaders();
                    SECURITY_HEADERS.forEach(h::set);
                    if (!cacheable) {
                        h.set(HttpHeaders.CACHE_CONTROL, "no-store");
                        h.remove(HttpHeaders.EXPIRES);
                        h.remove(HttpHeaders.PRAGMA);
                    }
                    return Mono.empty();
                });

        ServerHttpRequest request = exchange.getRequest();
        if (headerBytes(request.getHeaders()) > MAX_HEADER_BYTES) {
            return Problems.write(
                    exchange,
                    ErrorCode.REQUEST_HEADERS_TOO_LARGE,
                    "Request headers must be at most 16 KB in total.");
        }
        long length = request.getHeaders().getContentLength();
        if (length > MAX_BODY_BYTES) {
            return Problems.write(
                    exchange,
                    ErrorCode.PAYLOAD_TOO_LARGE,
                    "The request body must be at most 1 MB.");
        }
        if (length >= 0) {
            return chain.filter(exchange); // the server reads no more than Content-Length
        }
        return chain.filter(exchange.mutate().request(new Limited(request)).build());
    }

    /**
     * Bytes of the header block as sent: {@code name: value\r\n} per value. Header values are
     * ISO-8859-1 on the wire, so a char is a byte.
     */
    static long headerBytes(HttpHeaders headers) {
        long total = 0;
        for (Map.Entry<String, List<String>> e : headers.headerSet()) {
            for (String v : e.getValue()) {
                total += e.getKey().length() + 2L + v.length() + 2L;
            }
        }
        return total;
    }

    /** A body without Content-Length (chunked): counted as it streams, cut at the limit. */
    static final class Limited extends ServerHttpRequestDecorator {

        Limited(ServerHttpRequest delegate) {
            super(delegate);
        }

        @Override
        public Flux<DataBuffer> getBody() {
            long[] seen = {0};
            return super.getBody()
                    .handle((buffer, sink) -> {
                        seen[0] += buffer.readableByteCount();
                        if (seen[0] > MAX_BODY_BYTES) {
                            DataBufferUtils.release(buffer);
                            sink.error(
                                    new ResponseStatusException(
                                            HttpStatus.PAYLOAD_TOO_LARGE,
                                            "The request body must be at most 1 MB."));
                        } else {
                            sink.next(buffer);
                        }
                    });
        }
    }
}
