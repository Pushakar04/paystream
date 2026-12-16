package com.paystream.payment.application;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.payment.domain.Actor;
import com.paystream.payment.idempotency.IdempotencyScope;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.IdempotentResult;
import com.paystream.security.Caller;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.ConcurrencyFailureException;
import tools.jackson.databind.ObjectMapper;

/**
 * Rules every merchant request to this service shares (payments since Phase 3, refunds since Phase
 * 9): who owns a resource, the idempotency scope, the actor, metadata limits, and the one retry
 * after a concurrency failure.
 */
final class MerchantRequests {

    static final int MAX_METADATA_KEYS = 20;
    static final int MAX_METADATA_KEY_LENGTH = 40;
    static final int MAX_METADATA_VALUE_LENGTH = 500;

    private MerchantRequests() {}

    /**
     * Another merchant's resource is "not found", never "forbidden" (no existence leak). An API key
     * sees only its own mode; a dashboard user sees both.
     *
     * @param noun "Payment" or "Refund", for the messages
     */
    static void requireVisible(Caller caller, UUID merchantId, boolean livemode, String noun) {
        if (!merchantId.equals(caller.merchantId())) {
            throw new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, noun + " not found.");
        }
        if (caller.isApiKey() && livemode != (caller.mode() == ApiKeyMode.LIVE)) {
            String mode = livemode ? "live" : "test";
            throw new PaystreamException(
                    ErrorCode.MODE_MISMATCH,
                    "This "
                            + noun.toLowerCase(java.util.Locale.ROOT)
                            + " is a "
                            + mode
                            + "-mode "
                            + noun.toLowerCase(java.util.Locale.ROOT)
                            + "; use a "
                            + mode
                            + " API key.");
        }
    }

    static IdempotencyScope scope(Caller caller, IdempotentCall call) {
        return new IdempotencyScope(
                caller.merchantId(), caller.mode() == ApiKeyMode.LIVE, call.key());
    }

    static Actor actor(Caller caller) {
        return caller.isApiKey()
                ? Actor.apiKey(caller.subjectId())
                : Actor.user(caller.subjectId());
    }

    /**
     * The retry wraps the whole idempotent execution: a second attempt re-reads the payment and
     * re-applies the rule (which now answers truthfully, e.g. "payment is EXPIRED"), and first
     * checks whether a same-key request has meanwhile committed (then it replays that instead).
     */
    static IdempotentResult withOneRetryOnConflict(
            MeterRegistry meters, String operation, Supplier<IdempotentResult> work) {
        for (int attempt = 1; ; attempt++) {
            try {
                return work.get();
            } catch (ConcurrencyFailureException e) {
                // optimistic conflict, or a lock wait timeout / deadlock victim: both transient
                meters.counter("paystream.payments.optimistic.conflicts", "operation", operation)
                        .increment();
                if (attempt == 2) {
                    throw new PaystreamException(
                            ErrorCode.CONCURRENT_MODIFICATION,
                            "The payment was modified concurrently; retry the request.");
                }
            }
        }
    }

    static String metadataJson(ObjectMapper json, Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        if (metadata.size() > MAX_METADATA_KEYS) {
            throw invalid("metadata can have at most " + MAX_METADATA_KEYS + " keys");
        }
        metadata.forEach((k, v) -> {
            if (k.isEmpty() || k.length() > MAX_METADATA_KEY_LENGTH) {
                throw invalid("metadata keys must be 1-" + MAX_METADATA_KEY_LENGTH + " chars");
            }
            if (v == null || v.length() > MAX_METADATA_VALUE_LENGTH) {
                throw invalid(
                        "metadata values must be strings of at most "
                                + MAX_METADATA_VALUE_LENGTH
                                + " chars");
            }
        });
        return json.writeValueAsString(metadata);
    }

    static PaystreamException invalid(String detail) {
        return new PaystreamException(ErrorCode.VALIDATION_FAILED, detail + ".");
    }
}
