package com.paystream.notification.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.endpoint.Endpoint;
import com.paystream.notification.infrastructure.DeliveryLogStore.Attempt;
import com.paystream.notification.infrastructure.DeliveryLogStore.Entry;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/** Wire format of {@code /v1/webhook-endpoints} (snake_case, design §5.1). */
public final class Dtos {

    private Dtos() {}

    public record CreateEndpointRequest(
            @NotNull String url,
            @Size(max = 255) String description,
            @NotNull List<String> enabledEvents,
            Boolean livemode) {}

    public record UpdateEndpointRequest(
            String url,
            @Size(max = 255) String description,
            List<String> enabledEvents,
            Boolean disabled) {}

    /** ISO-8601 duration, e.g. {@code "PT24H"}; {@code "PT0S"} drops the old secret at once. */
    public record RotateSecretRequest(String expirePreviousIn) {}

    public record ListResponse<T>(String object, List<T> data) {
        static <T> ListResponse<T> of(List<T> data) {
            return new ListResponse<>("list", data);
        }
    }

    /**
     * @param secret present only in the create and rotate responses: it is shown once
     * @param previousSecretExpiresAt while a rotation overlap runs: until then both secrets sign
     */
    public record EndpointResponse(
            String id,
            String object,
            boolean livemode,
            String url,
            String description,
            List<String> enabledEvents,
            String status,
            String disabledReason,
            Instant previousSecretExpiresAt,
            Instant createdAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) String secret) {

        static EndpointResponse of(Endpoint e, String secret, Instant now) {
            return new EndpointResponse(
                    PublicIds.encode(IdPrefix.WEBHOOK_ENDPOINT, e.id()),
                    "webhook_endpoint",
                    e.livemode(),
                    e.url(),
                    e.description(),
                    e.enabledEvents(),
                    e.status().name().toLowerCase(Locale.ROOT),
                    e.disabledReason() == null
                            ? null
                            : e.disabledReason().name().toLowerCase(Locale.ROOT),
                    e.previousActiveAt(now) ? e.previousExpiresAt() : null,
                    e.createdAt(),
                    secret);
        }
    }

    /** A cursor-paginated list: {@code has_more} says there is a next page. */
    public record PageResponse<T>(String object, List<T> data, boolean hasMore) {
        static <T> PageResponse<T> of(List<T> data, boolean hasMore) {
            return new PageResponse<>("list", data, hasMore);
        }
    }

    /** One attempt in the log. {@code error} null: the endpoint answered 2xx. */
    public record AttemptResponse(
            int attempt,
            boolean redelivery,
            Instant startedAt,
            int durationMs,
            Integer statusCode,
            String error) {

        static AttemptResponse of(Attempt a) {
            return a == null
                    ? null
                    : new AttemptResponse(
                            a.attempt(),
                            a.redelivery(),
                            a.startedAt(),
                            a.durationMs(),
                            a.statusCode(),
                            a.errorKind());
        }
    }

    /**
     * @param attemptCount attempts made so far (a redelivery adds one)
     * @param lastAttempt the latest recorded attempt, null before the first result
     * @param attempts every attempt, oldest first: only on {@code GET /v1/webhook-deliveries/{id}}
     */
    public record DeliveryResponse(
            String id,
            String object,
            boolean livemode,
            String endpointId,
            String eventId,
            String eventType,
            String status,
            int attemptCount,
            Instant nextAttemptAt,
            String deadReason,
            AttemptResponse lastAttempt,
            Instant createdAt,
            Instant completedAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<AttemptResponse> attempts) {

        static DeliveryResponse of(Entry e, List<Attempt> attempts) {
            return new DeliveryResponse(
                    PublicIds.encode(IdPrefix.WEBHOOK_DELIVERY, e.id()),
                    "webhook_delivery",
                    e.livemode(),
                    PublicIds.encode(IdPrefix.WEBHOOK_ENDPOINT, e.endpointId()),
                    PublicIds.encode(IdPrefix.EVENT, e.eventId()),
                    e.eventType(),
                    e.status().toLowerCase(Locale.ROOT),
                    e.attempts(),
                    e.nextAttemptAt(),
                    e.deadReason(),
                    AttemptResponse.of(e.lastAttempt()),
                    e.createdAt(),
                    e.completedAt(),
                    attempts == null ? null : attempts.stream().map(AttemptResponse::of).toList());
        }
    }
}
