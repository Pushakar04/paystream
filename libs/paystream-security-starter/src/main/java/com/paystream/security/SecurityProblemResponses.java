package com.paystream.security;

import com.paystream.common.error.ErrorCode;
import com.paystream.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * 401/403 responses produced by Spring Security's filters. They run before Spring MVC, so the
 * {@code @RestControllerAdvice} never sees them; this writes the same problem+json shape by hand.
 *
 * <p>The 401 detail is deliberately vague: "missing", "expired" and "bad signature" all look the
 * same to the caller (the reason is logged by Spring Security at DEBUG).
 */
public final class SecurityProblemResponses {

    private SecurityProblemResponses() {}

    public static AuthenticationEntryPoint entryPoint(ObjectMapper mapper) {
        return (request, response, ex) ->
                write(
                        response,
                        mapper,
                        ErrorCode.AUTHENTICATION_FAILED,
                        "Missing or invalid credentials.");
    }

    public static AccessDeniedHandler accessDeniedHandler(ObjectMapper mapper) {
        return (request, response, ex) ->
                write(
                        response,
                        mapper,
                        ErrorCode.FORBIDDEN,
                        "You are not allowed to access this resource.");
    }

    static void write(
            HttpServletResponse response, ObjectMapper mapper, ErrorCode code, String detail)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://docs.paystream.dev/errors/" + code.slug());
        body.put("title", code.title());
        body.put("status", code.httpStatus());
        body.put("detail", detail);
        body.put("code", code.name());
        body.put("request_id", RequestIdFilter.current());
        response.setStatus(code.httpStatus());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (code == ErrorCode.AUTHENTICATION_FAILED) {
            response.setHeader("WWW-Authenticate", "Bearer");
        }
        mapper.writeValue(response.getOutputStream(), body);
    }
}
