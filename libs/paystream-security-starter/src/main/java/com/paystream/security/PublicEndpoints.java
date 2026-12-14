package com.paystream.security;

import java.util.List;

/**
 * Endpoints of a service that work without a USER/API_KEY/SERVICE passport (they still accept an
 * ANONYMOUS one, which carries the client IP). Declare one as a bean; without it, every endpoint
 * except actuator health/info/prometheus and {@code /error} needs an authenticated caller.
 *
 * @param posts Ant-style path patterns open for POST
 * @param gets Ant-style path patterns open for GET
 */
public record PublicEndpoints(List<String> posts, List<String> gets) {

    public PublicEndpoints {
        posts = List.copyOf(posts);
        gets = List.copyOf(gets);
    }

    public static PublicEndpoints none() {
        return new PublicEndpoints(List.of(), List.of());
    }
}
