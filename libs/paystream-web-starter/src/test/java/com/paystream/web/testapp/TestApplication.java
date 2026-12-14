package com.paystream.web.testapp;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.time.Duration;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Minimal application used only to test the starter. It lives in a sub-package so component
 * scanning does NOT pick up the starter's classes: they must arrive through auto-configuration,
 * exactly as they will in a real service.
 */
@SpringBootApplication
public class TestApplication {

    record CreateThing(@NotBlank String merchantReference, @Positive long amount) {}

    @RestController
    static class ThingController {

        @PostMapping("/things")
        String create(@Valid @RequestBody CreateThing request) {
            return "ok";
        }

        @GetMapping("/business-error")
        String businessError() {
            throw new PaystreamException(ErrorCode.PAYMENT_EXPIRED, "Payment expired at 10:45.");
        }

        @GetMapping("/in-progress")
        String inProgress() {
            throw PaystreamException.retryLater(
                    ErrorCode.REQUEST_IN_PROGRESS, "Still working.", Duration.ofMillis(200));
        }

        @GetMapping("/bug")
        String bug() {
            throw new IllegalStateException("db password is hunter2");
        }
    }
}
