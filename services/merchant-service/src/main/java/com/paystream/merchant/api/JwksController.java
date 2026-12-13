package com.paystream.merchant.api;

import com.paystream.merchant.security.SigningKeys;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Public keys that verify dashboard access tokens (RFC 7517 JWK Set). Public by design: knowing a
 * public key lets you verify signatures, not create them. The gateway caches this; during a key
 * rotation both the old and the new key are listed.
 */
@RestController
public class JwksController {

    private final SigningKeys signingKeys;

    public JwksController(SigningKeys signingKeys) {
        this.signingKeys = signingKeys;
    }

    @GetMapping("/.well-known/jwks.json")
    public ResponseEntity<Map<String, Object>> jwks() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic())
                .body(signingKeys.publicJwkSet().toJSONObject());
    }
}
