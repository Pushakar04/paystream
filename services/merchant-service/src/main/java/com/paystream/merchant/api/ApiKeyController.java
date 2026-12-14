package com.paystream.merchant.api;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.merchant.api.Dtos.ApiKeyResponse;
import com.paystream.merchant.api.Dtos.CreateApiKeyRequest;
import com.paystream.merchant.api.Dtos.CreatedApiKeyResponse;
import com.paystream.merchant.api.Dtos.ListResponse;
import com.paystream.merchant.api.Dtos.RotateApiKeyRequest;
import com.paystream.merchant.application.ApiKeyService;
import com.paystream.merchant.security.Caller;
import jakarta.validation.Valid;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/api-keys")
public class ApiKeyController {

    static final int DEFAULT_GRACE_HOURS = 24;

    private final ApiKeyService apiKeys;
    private final Clock clock;

    public ApiKeyController(ApiKeyService apiKeys, Clock clock) {
        this.apiKeys = apiKeys;
        this.clock = clock;
    }

    @PostMapping
    public ResponseEntity<CreatedApiKeyResponse> create(
            @AuthenticationPrincipal Caller caller,
            @Valid @RequestBody CreateApiKeyRequest request) {
        return created(
                apiKeys.create(caller, request.name(), ApiKeyMode.fromLower(request.mode())));
    }

    @GetMapping
    public ListResponse<ApiKeyResponse> list(@AuthenticationPrincipal Caller caller) {
        Instant now = clock.instant();
        return new ListResponse<>(
                apiKeys.list(caller).stream().map(k -> ApiKeyResponse.of(k, now)).toList());
    }

    @PostMapping("/{keyId}/rotate")
    public ResponseEntity<CreatedApiKeyResponse> rotate(
            @AuthenticationPrincipal Caller caller,
            @PathVariable String keyId,
            @Valid @RequestBody(required = false) RotateApiKeyRequest request) {
        int hours =
                request == null || request.expirePreviousInHours() == null
                        ? DEFAULT_GRACE_HOURS
                        : request.expirePreviousInHours();
        return created(apiKeys.rotate(caller, PublicIds.decode(IdPrefix.API_KEY, keyId), hours));
    }

    @DeleteMapping("/{keyId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@AuthenticationPrincipal Caller caller, @PathVariable String keyId) {
        apiKeys.revoke(caller, PublicIds.decode(IdPrefix.API_KEY, keyId));
    }

    private static ResponseEntity<CreatedApiKeyResponse> created(ApiKeyService.IssuedKey issued) {
        return ResponseEntity.created(URI.create("/v1/api-keys/" + issued.key().publicId()))
                .cacheControl(CacheControl.noStore())
                .body(CreatedApiKeyResponse.of(issued.key(), issued.plaintext()));
    }
}
