package com.paystream.security.app;

import com.paystream.security.Caller;
import java.util.Map;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** A minimal service using the starter with zero security code and no PublicEndpoints bean. */
@SpringBootApplication
public class SecuredTestApplication {

    @RestController
    static class Endpoints {

        @GetMapping("/v1/whoami")
        Map<String, Object> whoami(@AuthenticationPrincipal Caller caller) {
            return Map.of("type", caller.type().name(), "merchant", caller.merchantId().toString());
        }

        @PostMapping("/internal/v1/ping")
        Map<String, String> internalPing() {
            return Map.of("pong", "ok");
        }
    }
}
