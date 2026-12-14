package com.paystream.merchant.api;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.merchant.api.Dtos.VerifyApiKeyRequest;
import com.paystream.merchant.api.Dtos.VerifyApiKeyResponse;
import com.paystream.merchant.application.ApiKeyService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Called only by the gateway, on an API-key cache miss. Requires a SERVICE passport (see {@code
 * SecurityConfig}) and is never routed from the internet.
 *
 * <p>POST with the key in the body, not {@code GET /{key}}: URLs end up in access logs, proxies and
 * traces; request bodies don't.
 */
@RestController
@RequestMapping("/internal/v1/api-keys")
public class InternalApiKeyController {

    private final ApiKeyService apiKeys;

    public InternalApiKeyController(ApiKeyService apiKeys) {
        this.apiKeys = apiKeys;
    }

    @PostMapping("/verify")
    public VerifyApiKeyResponse verify(@Valid @RequestBody VerifyApiKeyRequest request) {
        ApiKeyService.VerifiedKey verified =
                apiKeys.verify(request.apiKey())
                        .orElseThrow(() ->
                                new PaystreamException(
                                        ErrorCode.AUTHENTICATION_FAILED, "Invalid API key."));
        return new VerifyApiKeyResponse(
                verified.key().publicId(),
                verified.merchant().publicId(),
                verified.key().getMode().lower(),
                verified.key().getExpiresAt());
    }
}
