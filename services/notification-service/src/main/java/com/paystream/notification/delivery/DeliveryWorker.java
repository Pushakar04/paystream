package com.paystream.notification.delivery;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.endpoint.UrlPolicy;
import com.paystream.notification.infrastructure.Binary;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.notification.infrastructure.DeliveryStore.Claimed;
import com.paystream.notification.infrastructure.DeliveryStore.Job;
import com.paystream.notification.infrastructure.DeliveryStore.Result;
import com.paystream.notification.secret.SecretCipher;
import com.paystream.notification.secret.SecretCipher.SecretUnreadableException;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One attempt of one claimed delivery (design §2.5): read, sign, POST <b>with no transaction
 * open</b>, then record the result in a short transaction guarded by the attempt number.
 */
public class DeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    /** Failures that say something about the merchant's endpoint (they start auto-disable). */
    static final Set<String> ENDPOINT_FAILURES =
            Set.of("http_status", "timeout", "connect", "tls", "dns", "blocked_address", "io");

    private final DeliveryStore store;
    private final TransactionTemplate tx;
    private final SecretCipher cipher;
    private final UrlPolicy urls;
    private final WebhookHttpClient strict;
    private final WebhookHttpClient local;
    private final HostLimiter limiter;
    private final RetrySchedule schedule;
    private final MeterRegistry meters;
    private final Clock clock;

    public DeliveryWorker(
            DeliveryStore store,
            TransactionTemplate tx,
            SecretCipher cipher,
            UrlPolicy urls,
            WebhookHttpClient strict,
            WebhookHttpClient local,
            HostLimiter limiter,
            RetrySchedule schedule,
            MeterRegistry meters,
            Clock clock) {
        this.store = store;
        this.tx = tx;
        this.cipher = cipher;
        this.urls = urls;
        this.strict = strict;
        this.local = local;
        this.limiter = limiter;
        this.schedule = schedule;
        this.meters = meters;
        this.clock = clock;
    }

    public void deliver(Claimed claim) {
        Job job = store.job(claim).orElse(null);
        if (job == null) {
            return; // the claim is no longer ours (its lease expired and it was re-claimed)
        }
        if (!job.endpointStatus().equals("ENABLED")) {
            // Disabled or deleted after the delivery was created: not sent (§2.9). DISABLED ones
            // can be redelivered once the endpoint is enabled again (10c).
            String reason =
                    job.endpointStatus().equals("DELETED")
                            ? "endpoint_deleted"
                            : "endpoint_disabled";
            Instant now = clock.instant();
            finish(
                    job,
                    new Result(
                            claim.deliveryId(),
                            claim.attempt(),
                            now,
                            0,
                            null,
                            reason,
                            null,
                            reason,
                            job.redelivery(),
                            now));
            return;
        }
        URI url = URI.create(job.url());
        boolean localException = urls.localException(url.getHost(), job.livemode());
        WebhookHttpClient client = localException ? local : strict;
        if (client == null || (!localException && !"https".equalsIgnoreCase(url.getScheme()))) {
            fail(job, claim, clock.instant(), 0, null, "blocked_address");
            return;
        }
        HostLimiter.Permit permit = limiter.tryAcquire(url.getHost());
        if (permit == null) {
            // The host is at its limit: give the claim back, no attempt spent (§2.8)
            store.unclaim(claim, clock.instant());
            meters.counter("paystream.webhooks.host_limited").increment();
            return;
        }
        try (permit) {
            Instant started = clock.instant();
            List<String> secrets;
            try {
                secrets = secrets(job, started);
            } catch (SecretUnreadableException e) {
                // Our fault, not the merchant's: nothing is sent, the schedule continues so a
                // deploy with the right key recovers (F10-j).
                log.error(
                        "Webhook secret of endpoint {} can't be decrypted: {}",
                        PublicIds.encode(IdPrefix.WEBHOOK_ENDPOINT, job.endpointId()),
                        e.getMessage());
                fail(job, claim, started, 0, null, "secret_unreadable");
                return;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            String eventId = PublicIds.encode(IdPrefix.EVENT, job.eventId());
            headers.put("Paystream-Event-Id", eventId);
            headers.put("Paystream-Event-Type", job.eventType());
            headers.put(
                    Signer.HEADER, Signer.header(started.getEpochSecond(), job.body(), secrets));
            WebhookHttpClient.Response r = client.post(url, headers, job.body());
            if (claim.attempt() == 1) {
                meters.timer("paystream.webhooks.first_attempt_delay")
                        .record(Duration.between(job.eventCreatedAt(), started));
            }
            if (r.errorKind() == null) {
                Instant now = clock.instant();
                finish(
                        job,
                        new Result(
                                claim.deliveryId(),
                                claim.attempt(),
                                started,
                                r.durationMs(),
                                r.statusCode(),
                                null,
                                null,
                                null,
                                job.redelivery(),
                                now));
            } else {
                fail(job, claim, started, r.durationMs(), r.statusCode(), r.errorKind());
            }
        }
    }

    private void fail(
            Job job, Claimed claim, Instant started, long durationMs, Integer status, String kind) {
        Instant now = clock.instant();
        // A redelivery is one extra attempt: if it fails, DEAD again; the schedule doesn't restart
        Instant next =
                job.redelivery()
                        ? null
                        : schedule.next(
                                        claim.attempt(),
                                        now,
                                        ThreadLocalRandom.current()::nextDouble)
                                .orElse(null);
        String dead =
                next != null ? null : job.redelivery() ? "redelivery_failed" : "schedule_exhausted";
        finish(
                job,
                new Result(
                        claim.deliveryId(),
                        claim.attempt(),
                        started,
                        durationMs,
                        status,
                        kind,
                        next,
                        dead,
                        job.redelivery(),
                        now));
    }

    private void finish(Job job, Result result) {
        boolean recorded =
                Boolean.TRUE.equals(
                        tx.execute(s -> {
                            if (!store.record(result)) {
                                return false; // stale: a newer claim owns the row
                            }
                            if (result.errorKind() == null) {
                                store.endpointSucceeded(job.endpointId());
                            } else if (ENDPOINT_FAILURES.contains(result.errorKind())) {
                                store.endpointFailed(job.endpointId(), result.startedAt());
                            }
                            return true;
                        }));
        String outcome =
                !recorded
                        ? "stale"
                        : result.errorKind() == null
                                ? "succeeded"
                                : result.deadReason() != null ? "dead" : "retry";
        meters.counter(
                        "paystream.webhooks.attempts",
                        "outcome",
                        outcome,
                        "error",
                        result.errorKind() == null ? "none" : result.errorKind())
                .increment();
        if (recorded && result.deadReason() != null) {
            log.warn(
                    "Webhook delivery {} is DEAD ({}) after attempt {}",
                    PublicIds.encode(IdPrefix.WEBHOOK_DELIVERY, result.deliveryId()),
                    result.deadReason().toLowerCase(Locale.ROOT),
                    result.attempt());
        }
    }

    /** The current secret, then the previous one while the rotation overlap lasts (§2.10). */
    private List<String> secrets(Job job, Instant now) {
        byte[] aad = Binary.bytes(job.endpointId());
        List<String> out = new ArrayList<>(2);
        out.add(cipher.decrypt(job.secretCiphertext(), job.secretKeyId(), aad));
        if (job.previousCiphertext() != null
                && job.previousExpiresAt() != null
                && job.previousExpiresAt().isAfter(now)) {
            out.add(cipher.decrypt(job.previousCiphertext(), job.previousKeyId(), aad));
        }
        return out;
    }
}
