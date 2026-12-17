package com.paystream.notification.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.InvalidPublicIdException;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.api.Dtos.DeliveryResponse;
import com.paystream.notification.api.Dtos.ListResponse;
import com.paystream.notification.api.Dtos.PageResponse;
import com.paystream.notification.infrastructure.DeliveryLogStore.StoredEvent;
import com.paystream.notification.log.DeliveryLogService;
import com.paystream.notification.log.DeliveryLogService.Detail;
import com.paystream.notification.log.DeliveryLogService.Page;
import com.paystream.security.Caller;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Events, the delivery log and redelivery (design §5.1): HTTP only, rules in the service. */
@RestController
public class DeliveryController {

    private final DeliveryLogService log;

    public DeliveryController(DeliveryLogService log) {
        this.log = log;
    }

    /** The body exactly as sent: the bytes a merchant's signature check was computed over. */
    @GetMapping("/v1/events/{eventId}")
    public ResponseEntity<byte[]> event(
            @AuthenticationPrincipal Caller caller, @PathVariable String eventId) {
        StoredEvent e = log.event(caller, id(IdPrefix.EVENT, eventId, "event"));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(e.body());
    }

    @GetMapping("/v1/events/{eventId}/deliveries")
    public ListResponse<DeliveryResponse> eventDeliveries(
            @AuthenticationPrincipal Caller caller, @PathVariable String eventId) {
        return ListResponse.of(
                log.eventDeliveries(caller, id(IdPrefix.EVENT, eventId, "event")).stream()
                        .map(e -> DeliveryResponse.of(e, null))
                        .toList());
    }

    @GetMapping("/v1/webhook-endpoints/{endpointId}/deliveries")
    public PageResponse<DeliveryResponse> endpointLog(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String endpointId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer limit,
            @RequestParam(name = "starting_after", required = false) String startingAfter) {
        UUID after = null;
        if (startingAfter != null) {
            try {
                after = PublicIds.decode(IdPrefix.WEBHOOK_DELIVERY, startingAfter);
            } catch (InvalidPublicIdException e) {
                throw new PaystreamException(
                        ErrorCode.VALIDATION_FAILED, "starting_after must be a whd_ id.");
            }
        }
        Page page =
                log.endpointLog(
                        caller,
                        id(IdPrefix.WEBHOOK_ENDPOINT, endpointId, "webhook endpoint"),
                        status,
                        after,
                        limit);
        return PageResponse.of(
                page.data().stream().map(e -> DeliveryResponse.of(e, null)).toList(),
                page.hasMore());
    }

    @GetMapping("/v1/webhook-deliveries/{deliveryId}")
    public DeliveryResponse delivery(
            @AuthenticationPrincipal Caller caller, @PathVariable String deliveryId) {
        Detail d =
                log.delivery(caller, id(IdPrefix.WEBHOOK_DELIVERY, deliveryId, "webhook delivery"));
        return DeliveryResponse.of(d.delivery(), d.attempts());
    }

    @PostMapping("/v1/webhook-deliveries/{deliveryId}/redeliver")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public DeliveryResponse redeliver(
            @AuthenticationPrincipal Caller caller, @PathVariable String deliveryId) {
        return DeliveryResponse.of(
                log.redeliver(
                        caller, id(IdPrefix.WEBHOOK_DELIVERY, deliveryId, "webhook delivery")),
                null);
    }

    /** A malformed id is "no such …" (404), like another merchant's id (§2.11). */
    private static UUID id(IdPrefix prefix, String publicId, String what) {
        try {
            return PublicIds.decode(prefix, publicId);
        } catch (InvalidPublicIdException e) {
            throw new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, "No such " + what + ".");
        }
    }
}
