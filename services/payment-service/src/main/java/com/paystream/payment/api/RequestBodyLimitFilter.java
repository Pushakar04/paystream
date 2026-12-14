package com.paystream.payment.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Caps request bodies (16 KB by default, blueprint §7.3). Counting the bytes actually read also
 * covers chunked requests, which have no Content-Length to check up front.
 *
 * <p>The limit is enforced when the body is read, inside Spring MVC, so the 413 goes through the
 * normal problem+json handler.
 */
public class RequestBodyLimitFilter extends OncePerRequestFilter {

    private final long maxBytes;

    public RequestBodyLimitFilter(long maxBytes) {
        this.maxBytes = maxBytes;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(new LimitedRequest(request, maxBytes), response);
    }

    private static final class LimitedRequest extends HttpServletRequestWrapper {
        private final long maxBytes;
        private ServletInputStream stream;

        LimitedRequest(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream =
                        new LimitedStream(super.getInputStream(), getContentLengthLong(), maxBytes);
            }
            return stream;
        }
    }

    private static final class LimitedStream extends ServletInputStream {
        private final ServletInputStream in;
        private final long declaredLength;
        private final long maxBytes;
        private long read;

        LimitedStream(ServletInputStream in, long declaredLength, long maxBytes) {
            this.in = in;
            this.declaredLength = declaredLength;
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            check(0);
            int b = in.read();
            if (b >= 0) {
                check(++read);
            }
            return b;
        }

        @Override
        public int read(byte[] buf, int off, int len) throws IOException {
            check(0);
            int n = in.read(buf, off, len);
            if (n > 0) {
                read += n;
                check(read);
            }
            return n;
        }

        private void check(long count) {
            if (declaredLength > maxBytes || count > maxBytes) {
                throw new PaystreamException(
                        ErrorCode.PAYLOAD_TOO_LARGE,
                        "Request bodies are limited to " + maxBytes + " bytes.");
            }
        }

        @Override
        public boolean isFinished() {
            return in.isFinished();
        }

        @Override
        public boolean isReady() {
            return in.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            in.setReadListener(listener);
        }
    }
}
