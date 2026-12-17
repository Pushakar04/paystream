package com.paystream.notification.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.InvalidPublicIdException;
import com.paystream.common.id.PublicIds;
import com.paystream.notification.api.Dtos.CreateEndpointRequest;
import com.paystream.notification.api.Dtos.EndpointResponse;
import com.paystream.notification.api.Dtos.ListResponse;
import com.paystream.notification.api.Dtos.RotateSecretRequest;
import com.paystream.notification.api.Dtos.UpdateEndpointRequest;
import com.paystream.notification.endpoint.EndpointService;
import com.paystream.notification.endpoint.EndpointService.Changes;
import com.paystream.notification.endpoint.EndpointService.NewEndpoint;
import com.paystream.notification.endpoint.EndpointService.WithSecret;
import com.paystream.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/webhook-endpoints}: HTTP only; the rules are in {@link EndpointService}. */
@RestController
@RequestMapping("/v1/webhook-endpoints")
public class EndpointController {

    private final EndpointService endpoints;
    private final Clock clock;

    public EndpointController(EndpointService endpoints, Clock clock) {
        this.endpoints = endpoints;
        this.clock = clock;
    }

    @PostMapping
    public ResponseEntity<EndpointResponse> create(
            @AuthenticationPrincipal Caller caller,
            @Valid @RequestBody CreateEndpointRequest request) {
        WithSecret created =
                endpoints.create(
                        caller,
                        new NewEndpoint(
                                request.url(),
                                request.description(),
                                request.enabledEvents(),
                                request.livemode()));
        EndpointResponse body =
                EndpointResponse.of(created.endpoint(), created.secret(), clock.instant());
        return ResponseEntity.created(URI.create("/v1/webhook-endpoints/" + body.id()))
                .cacheControl(CacheControl.noStore())
                .body(body);
    }

    @GetMapping
    public ListResponse<EndpointResponse> list(
            @AuthenticationPrincipal Caller caller,
            @RequestParam(required = false) Boolean livemode) {
        var now = clock.instant();
        return ListResponse.of(
                endpoints.list(caller, livemode).stream()
                        .map(e -> EndpointResponse.of(e, null, now))
                        .toList());
    }

    @GetMapping("/{endpointId}")
    public EndpointResponse get(
            @AuthenticationPrincipal Caller caller, @PathVariable String endpointId) {
        return EndpointResponse.of(endpoints.get(caller, id(endpointId)), null, clock.instant());
    }

    @PatchMapping("/{endpointId}")
    public EndpointResponse update(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String endpointId,
            @Valid @RequestBody UpdateEndpointRequest request) {
        return EndpointResponse.of(
                endpoints.update(
                        caller,
                        id(endpointId),
                        new Changes(
                                request.url(),
                                request.description(),
                                request.enabledEvents(),
                                request.disabled())),
                null,
                clock.instant());
    }

    @DeleteMapping("/{endpointId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Caller caller, @PathVariable String endpointId) {
        endpoints.delete(caller, id(endpointId));
    }

    @PostMapping("/{endpointId}/rotate-secret")
    public ResponseEntity<EndpointResponse> rotate(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String endpointId,
            @RequestBody(required = false) RotateSecretRequest request) {
        WithSecret rotated =
                endpoints.rotate(
                        caller,
                        id(endpointId),
                        duration(request == null ? null : request.expirePreviousIn()));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(EndpointResponse.of(rotated.endpoint(), rotated.secret(), clock.instant()));
    }

    /** A malformed id is "no such endpoint" (404), like another merchant's id. */
    private static UUID id(String publicId) {
        try {
            return PublicIds.decode(IdPrefix.WEBHOOK_ENDPOINT, publicId);
        } catch (InvalidPublicIdException e) {
            throw new PaystreamException(ErrorCode.RESOURCE_NOT_FOUND, "No such webhook endpoint.");
        }
    }

    private static Duration duration(String iso) {
        if (iso == null) {
            return null;
        }
        try {
            return Duration.parse(iso);
        } catch (DateTimeParseException e) {
            throw new PaystreamException(
                    ErrorCode.VALIDATION_FAILED,
                    "expire_previous_in must be an ISO-8601 duration, e.g. PT24H.");
        }
    }
}
