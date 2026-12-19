package com.paystream.security.ops;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Turns {@code Authorization: Bearer pso_<operator>_<secret>} into an authenticated operator
 * (authority {@value #AUTHORITY}). Anything else leaves the request unauthenticated, and the
 * chain's entry point answers 401: a wrong token and no token look the same to the caller.
 */
public final class OperatorTokenFilter extends OncePerRequestFilter {

    public static final String AUTHORITY = "OPERATOR";

    /** Request attribute holding the operator's name once authenticated (read by the audit). */
    public static final String OPERATOR_ATTRIBUTE =
            OperatorTokenFilter.class.getName() + ".operator";

    private static final String BEARER = "Bearer ";

    private final OperatorTokens tokens;
    private final SecurityContextHolderStrategy contexts =
            SecurityContextHolder.getContextHolderStrategy();

    public OperatorTokenFilter(OperatorTokens tokens) {
        this.tokens = tokens;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        if (header != null && header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            tokens.authenticate(header.substring(BEARER.length()).strip())
                    .ifPresent(operator -> {
                        SecurityContext context = contexts.createEmptyContext();
                        context.setAuthentication(
                                UsernamePasswordAuthenticationToken.authenticated(
                                        operator,
                                        null,
                                        List.of(new SimpleGrantedAuthority(AUTHORITY))));
                        contexts.setContext(context);
                        request.setAttribute(OPERATOR_ATTRIBUTE, operator);
                    });
        }
        chain.doFilter(request, response);
    }
}
