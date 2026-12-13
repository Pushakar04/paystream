package com.paystream.merchant.api;

import com.paystream.merchant.api.Dtos.LoginRequest;
import com.paystream.merchant.api.Dtos.RefreshRequest;
import com.paystream.merchant.api.Dtos.TokenResponse;
import com.paystream.merchant.application.AuthService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dashboard sign-in. Token responses carry {@code Cache-Control: no-store} so no proxy or browser
 * cache keeps a copy of a credential.
 */
@RestController
@RequestMapping("/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
        return tokens(authService.login(request.email(), request.password()));
    }

    @PostMapping("/refresh")
    public ResponseEntity<TokenResponse> refresh(@Valid @RequestBody RefreshRequest request) {
        return tokens(authService.refresh(request.refreshToken()));
    }

    /** Possession of the refresh token is the authority to end its session (like RFC 7009). */
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest request) {
        authService.logout(request.refreshToken());
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<TokenResponse> tokens(AuthService.TokenPair pair) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(
                        new TokenResponse(
                                pair.accessToken(),
                                "Bearer",
                                pair.accessTtl().toSeconds(),
                                pair.refreshToken(),
                                pair.refreshTtl().toSeconds()));
    }
}
