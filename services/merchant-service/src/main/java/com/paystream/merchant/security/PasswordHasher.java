package com.paystream.merchant.security;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Password hashing with Argon2id, plus two protections around it.
 *
 * <ol>
 *   <li><b>Timing equalization.</b> For an unknown email we still verify against a dummy hash, so
 *       "no such user" and "wrong password" take the same time and can't be told apart.
 *   <li><b>A concurrency cap.</b> Argon2 is memory-hard on purpose: 19 MiB per hash. 100 concurrent
 *       logins would need ~2 GB, so an attacker could exhaust memory just by sending login
 *       requests. A semaphore bounds the hashes running at once; excess requests wait briefly and
 *       then get a 503 instead of taking the JVM down.
 * </ol>
 *
 * <p>Stored hashes look like {@code {argon2}$argon2id$v=19$m=19456,t=2,p=1$...}: the prefix names
 * the algorithm, so parameters can be raised later and old hashes still verify
 * (DelegatingPasswordEncoder).
 */
public class PasswordHasher {

    private final PasswordEncoder encoder;
    private final Semaphore permits;
    private final long acquireTimeoutMs;
    private final String dummyHash;

    public PasswordHasher(int maxConcurrentHashes, long acquireTimeoutMs) {
        // OWASP minimum for Argon2id: m=19 MiB, t=2, p=1.
        Argon2PasswordEncoder argon2 = new Argon2PasswordEncoder(16, 32, 1, 19_456, 2);
        this.encoder =
                new DelegatingPasswordEncoder(
                        "argon2", Map.of("argon2", argon2, "bcrypt", new BCryptPasswordEncoder()));
        this.permits = new Semaphore(maxConcurrentHashes, true);
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.dummyHash = encoder.encode("dummy-password-used-only-for-timing");
    }

    public String hash(String rawPassword) {
        return withPermit(() -> encoder.encode(rawPassword));
    }

    public boolean matches(String rawPassword, String storedHash) {
        return withPermit(() -> encoder.matches(rawPassword, storedHash));
    }

    /** Same cost as {@link #matches}, always false. */
    public boolean matchesDummy(String rawPassword) {
        withPermit(() -> encoder.matches(rawPassword, dummyHash));
        return false;
    }

    private <T> T withPermit(java.util.function.Supplier<T> work) {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            throw new PaystreamException(
                    ErrorCode.SERVICE_UNAVAILABLE, "Too many concurrent sign-ins. Retry shortly.");
        }
        try {
            return work.get();
        } finally {
            permits.release();
        }
    }
}
