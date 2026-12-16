package com.paystream.payment.api;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.payment.idempotency.IdempotentCall;
import com.paystream.payment.idempotency.IdempotentResult;
import com.paystream.payment.idempotency.RequestFingerprint;
import com.paystream.payment.idempotency.StoredResponse;
import java.net.URI;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.ObjectMapper;

/**
 * The HTTP side of idempotent mutations (Phase 4), shared by the payment and refund controllers:
 * read the key, fingerprint the request, and answer with the JSON text the idempotency layer
 * stored, so a first response and its replays carry the same body; {@code Idempotency-Replayed}
 * tells them apart.
 */
final class IdempotentHttp {

    static final String REPLAYED_HEADER = "Idempotency-Replayed";

    private IdempotentHttp() {}

    /** The key's format is checked first; the fingerprint covers method, path and parsed body. */
    static IdempotentCall call(
            ObjectMapper json, String idempotencyKey, String path, Object request) {
        String key = IdempotencyKeys.require(idempotencyKey);
        return new IdempotentCall(
                key,
                "POST",
                path,
                RequestFingerprint.of(
                        "POST", path, json.valueToTree(request == null ? Map.of() : request)));
    }

    /**
     * @param created when not null, the call created a resource with this prefix, found under
     *     {@code collection}: answer with its Location
     */
    static ResponseEntity<String> respond(
            IdempotentResult result, IdPrefix created, String collection) {
        StoredResponse r = result.response();
        ResponseEntity.BodyBuilder b =
                ResponseEntity.status(r.status())
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(REPLAYED_HEADER, Boolean.toString(result.replayed()));
        if (created != null && r.status() < 300) {
            b.location(URI.create(collection + "/" + PublicIds.encode(created, r.resourceId())));
        }
        return b.body(r.body());
    }
}
