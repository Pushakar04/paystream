package com.paystream.security.ops;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * One audit event per call to a non-public management endpoint, refused calls included (phase-13
 * §2.3, P13-4): logger {@value #LOGGER}, plus the counter {@code paystream.ops.actions}.
 *
 * <p>The action is {@code <endpoint>.<what>}: {@code what} is the body's {@code "action"} when it
 * has one ({@code projections.rebuild}), else the HTTP method ({@code reconciliation.post}). A
 * refused call's path is the caller's choice, so it never becomes a metric tag (unbounded tags) and
 * is logged only truncated. The token is never logged.
 */
public final class OperatorAudit extends OncePerRequestFilter {

    public static final String LOGGER = "paystream.audit";
    public static final String METER = "paystream.ops.actions";

    private static final Logger AUDIT = LoggerFactory.getLogger(LOGGER);
    private static final Pattern ENDPOINT = Pattern.compile("/([a-z][a-zA-Z0-9-]{0,39})(?:/.*)?");
    private static final Pattern BODY_ACTION =
            Pattern.compile("\"action\"\\s*:\\s*\"([a-z_]{1,32})\"");
    private static final int BODY_LIMIT = 4096;

    private final RequestMatcher open;
    private final String basePath;
    private final MeterRegistry meters;

    /**
     * @param open requests that are public (health, info, prometheus): not audited
     * @param basePath the actuator base path ({@code /actuator})
     * @param meters may be null (no metrics)
     */
    public OperatorAudit(RequestMatcher open, String basePath, MeterRegistry meters) {
        this.open = open;
        this.basePath = basePath;
        this.meters = meters;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return open.matches(request);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        ContentCachingRequestWrapper cached = new ContentCachingRequestWrapper(request, BODY_LIMIT);
        try {
            chain.doFilter(cached, response);
        } finally {
            record(cached, response.getStatus());
        }
    }

    private void record(ContentCachingRequestWrapper request, int status) {
        Object operator = request.getAttribute(OperatorTokenFilter.OPERATOR_ATTRIBUTE);
        String outcome = outcome(status);
        String action = operator == null ? "none" : action(request);
        if (meters != null) {
            meters.counter(METER, "action", action, "outcome", outcome).increment();
        }
        String who = operator == null ? "-" : operator.toString();
        var event =
                (operator == null ? AUDIT.atWarn() : AUDIT.atInfo())
                        .addKeyValue("audit.operator", who)
                        .addKeyValue("audit.action", action)
                        .addKeyValue("audit.outcome", outcome)
                        .addKeyValue("audit.status", status)
                        .addKeyValue("audit.client_ip", request.getRemoteAddr());
        if (operator == null) {
            String attempted = truncate(request.getMethod() + " " + path(request));
            event.addKeyValue("audit.request", attempted)
                    .log("operator call refused: {} ({})", attempted, status);
        } else {
            // The facts are in the text too: the local profile logs plain text, without key-values.
            event.log("operator action: {} {} {} ({})", who, action, outcome, status);
        }
    }

    private String action(ContentCachingRequestWrapper request) {
        Matcher endpoint = ENDPOINT.matcher(path(request));
        String id = endpoint.matches() ? endpoint.group(1) : "other";
        Matcher body =
                BODY_ACTION.matcher(
                        new String(request.getContentAsByteArray(), StandardCharsets.UTF_8));
        String what = body.find() ? body.group(1) : request.getMethod().toLowerCase();
        return id + "." + what;
    }

    private String path(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith(basePath) ? uri.substring(basePath.length()) : uri;
    }

    static String outcome(int status) {
        if (status == 401 || status == 403) {
            return "refused";
        }
        if (status >= 500) {
            return "failed";
        }
        return status >= 400 ? "rejected" : "ok";
    }

    private static String truncate(String s) {
        return s.length() <= 100 ? s : s.substring(0, 100) + "…";
    }
}
