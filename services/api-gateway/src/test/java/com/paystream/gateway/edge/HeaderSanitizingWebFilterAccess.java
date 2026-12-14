package com.paystream.gateway.edge;

/** Test access to package-private helpers. */
public final class HeaderSanitizingWebFilterAccess {

    private HeaderSanitizingWebFilterAccess() {}

    public static boolean isSpoofable(String header) {
        return HeaderSanitizingWebFilter.isSpoofable(header);
    }

    public static boolean upstreamUnavailable(Throwable t) {
        return ProblemJsonErrorHandler.isUpstreamUnavailable(t);
    }
}
