package com.paystream.gateway.edge;

import com.paystream.common.error.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Errors that escape the filters: no matching route (404), method not allowed, upstream connection
 * failures, bugs. Runs before Spring Boot's default handler (order -1), which would answer with its
 * own JSON shape and could include internal details.
 */
@Component
@Order(-2)
public class ProblemJsonErrorHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemJsonErrorHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (ex instanceof ResponseStatusException rse && rse.getStatusCode().is4xxClientError()) {
            ErrorCode code = ErrorCode.fromHttpStatus(rse.getStatusCode().value());
            return Problems.write(exchange, code, code.title() + ".");
        }
        if (isUpstreamUnavailable(ex)) {
            log.warn(
                    "Upstream unavailable for request {}: {}",
                    ExchangeAttributes.requestId(exchange),
                    ex.toString());
            return Problems.write(
                    exchange, ErrorCode.SERVICE_UNAVAILABLE, "Upstream service unavailable.");
        }
        log.error(
                "Unhandled gateway error for request {}",
                ExchangeAttributes.requestId(exchange),
                ex);
        return Problems.write(
                exchange,
                ErrorCode.INTERNAL_ERROR,
                "An unexpected error occurred. Quote the request_id when contacting support.");
    }

    /** Connection refused, or the gateway's own 502/503/504 (e.g. response timeout). */
    static boolean isUpstreamUnavailable(Throwable ex) {
        if (ex instanceof ResponseStatusException rse && rse.getStatusCode().is5xxServerError()) {
            return true;
        }
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof java.net.ConnectException) {
                return true;
            }
        }
        return false;
    }
}
