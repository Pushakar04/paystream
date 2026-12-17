package com.paystream.web.testapp;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Minimal application used only to test the starter. It lives in a sub-package so component
 * scanning does NOT pick up the starter's classes: they must arrive through auto-configuration,
 * exactly as they will in a real service.
 */
@SpringBootApplication
public class TestApplication {

    /** Requests inside {@code /slow} right now. */
    public static final AtomicInteger IN_FLIGHT = new AtomicInteger();

    @Bean
    MeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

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

        @GetMapping("/db-down")
        String dbDown() {
            // how a pool timeout arrives: Spring wraps the driver's exception, often twice
            throw new IllegalStateException(
                    "Could not open JDBC Connection",
                    new SQLTransientConnectionException(
                            "pool-1 - Connection is not available, mysql.internal:3306"));
        }

        @GetMapping("/sql-syntax")
        String sqlSyntax() {
            throw new IllegalStateException("bad grammar", new SQLSyntaxErrorException("oops"));
        }

        /** A slow request, for the graceful shutdown test (F11-l). */
        @GetMapping("/slow")
        String slow(@RequestParam long ms) throws InterruptedException {
            IN_FLIGHT.incrementAndGet();
            try {
                Thread.sleep(ms);
                return "done";
            } finally {
                IN_FLIGHT.decrementAndGet();
            }
        }

        @GetMapping("/bug")
        String bug() {
            throw new IllegalStateException("db password is hunter2");
        }
    }
}
