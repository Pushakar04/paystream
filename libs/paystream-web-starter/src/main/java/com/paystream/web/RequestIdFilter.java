package com.paystream.web;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives every request a request ID and makes it visible everywhere it is needed.
 *
 * <ul>
 *   <li>If the caller (or the API gateway) sent a well-formed {@code X-Request-Id}, it is reused,
 *       so one ID follows the request across services.
 *   <li>Otherwise a new {@code req_...} ID is generated. A malformed header is replaced rather than
 *       trusted: it ends up in logs, and unvalidated header values enable log injection.
 *   <li>The ID goes into the SLF4J MDC under {@value #MDC_KEY}, so every log line written while
 *       handling the request carries it (structured JSON logs include MDC fields automatically).
 *   <li>The ID is echoed in the response header and in error bodies, so a merchant can quote it to
 *       support.
 * </ul>
 *
 * <p>The request ID is not the same as the trace ID. The trace ID (OpenTelemetry, Phase 11/18)
 * links spans for tooling. The request ID is a short, stable handle for humans and clients.
 */
public class RequestIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Request-Id";
    public static final String MDC_KEY = "request_id";
    public static final String ATTRIBUTE = RequestIdFilter.class.getName() + ".requestId";

    private static final Pattern VALID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String requestId = resolve(request.getHeader(HEADER));
        request.setAttribute(ATTRIBUTE, requestId);
        response.setHeader(HEADER, requestId);
        MDC.put(MDC_KEY, requestId);
        try {
            chain.doFilter(request, response);
        } finally {
            // Servlet threads are pooled: always clean the MDC or the next request on this
            // thread would log the previous request's ID.
            MDC.remove(MDC_KEY);
        }
    }

    static String resolve(String incoming) {
        if (incoming != null && VALID.matcher(incoming).matches()) {
            return incoming;
        }
        return PublicIds.newId(IdPrefix.REQUEST);
    }

    /** The current request's ID, or {@code null} outside a request. */
    public static String current() {
        return MDC.get(MDC_KEY);
    }
}
