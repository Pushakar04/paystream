package com.paystream.notification.delivery;

import com.paystream.notification.delivery.SafeDnsResolver.BlockedAddressException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.HttpHostConnectException;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.classic.RequestFailedException;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;

/**
 * POSTs one webhook (design §2.7, §2.10). Apache HttpClient 5, because its DNS resolver is
 * pluggable ({@link SafeDnsResolver}). Deliberately:
 *
 * <ul>
 *   <li><b>no redirects</b>: a 3xx is a failure (a redirect could point anywhere, §2.7);
 *   <li><b>no automatic retries</b>: the retry schedule decides;
 *   <li><b>no proxy from system properties</b>: a forward proxy resolves the name itself, which
 *       would bypass the check;
 *   <li>connect timeout, and a <b>total</b> deadline enforced by aborting the request (a slow-drip
 *       response can't hold a worker longer);
 *   <li>at most 1 KB of the response is read, and nothing is stored (P10-11).
 * </ul>
 */
public final class WebhookHttpClient implements AutoCloseable {

    /** What one POST came to. {@code errorKind} null = 2xx. */
    public record Response(Integer statusCode, String errorKind, long durationMs) {}

    public static final String USER_AGENT = "Paystream-Webhooks/1.0";

    private final CloseableHttpClient client;
    private final Duration timeout;
    private final ScheduledExecutorService deadlines =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("webhook-deadline").factory());

    public WebhookHttpClient(
            SafeDnsResolver dns, Duration connectTimeout, Duration timeout, int maxConnections) {
        this.timeout = timeout;
        this.client =
                HttpClients.custom()
                        .setConnectionManager(
                                PoolingHttpClientConnectionManagerBuilder.create()
                                        .setDnsResolver(dns)
                                        .setMaxConnTotal(maxConnections)
                                        .setMaxConnPerRoute(maxConnections)
                                        .setDefaultConnectionConfig(
                                                ConnectionConfig.custom()
                                                        .setConnectTimeout(
                                                                Timeout.of(connectTimeout))
                                                        .setSocketTimeout(Timeout.of(timeout))
                                                        .build())
                                        .build())
                        .setDefaultRequestConfig(
                                RequestConfig.custom()
                                        .setResponseTimeout(Timeout.of(timeout))
                                        .setConnectionRequestTimeout(Timeout.of(connectTimeout))
                                        .setRedirectsEnabled(false)
                                        .build())
                        .disableRedirectHandling()
                        .disableAutomaticRetries()
                        .disableCookieManagement()
                        .disableAuthCaching()
                        .disableContentCompression() // no Accept-Encoding: we read 1 KB, raw
                        .setUserAgent(USER_AGENT)
                        .build(); // not useSystemProperties(): no proxy settings from the JVM
    }

    public Response post(URI url, Map<String, String> headers, byte[] body) {
        long start = System.nanoTime();
        HttpPost post = new HttpPost(url);
        headers.forEach(post::setHeader);
        post.setEntity(new ByteArrayEntity(body, ContentType.APPLICATION_JSON));
        ScheduledFuture<?> deadline =
                deadlines.schedule(post::cancel, timeout.toMillis(), TimeUnit.MILLISECONDS);
        try {
            int status =
                    client.execute(
                            post,
                            response -> {
                                if (response.getEntity() != null) {
                                    try (InputStream in = response.getEntity().getContent()) {
                                        in.readNBytes(1024); // read a little, store nothing
                                    }
                                }
                                return response.getCode();
                            });
            boolean ok = status >= 200 && status < 300;
            return new Response(status, ok ? null : "http_status", elapsed(start));
        } catch (IOException e) {
            return new Response(null, kind(e, post.isCancelled()), elapsed(start));
        } finally {
            deadline.cancel(false);
        }
    }

    static String kind(IOException e, boolean cancelled) {
        if (cancelled
                || e instanceof RequestFailedException
                || e instanceof ConnectTimeoutException
                || e instanceof SocketTimeoutException) {
            return "timeout";
        }
        if (e instanceof BlockedAddressException) {
            return "blocked_address";
        }
        if (e instanceof UnknownHostException) {
            return "dns";
        }
        if (e instanceof HttpHostConnectException
                || e instanceof ConnectException
                || e instanceof NoRouteToHostException) {
            return "connect";
        }
        if (e instanceof SSLException) {
            return "tls";
        }
        return "io";
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @Override
    public void close() throws IOException {
        deadlines.shutdownNow();
        client.close();
    }
}
