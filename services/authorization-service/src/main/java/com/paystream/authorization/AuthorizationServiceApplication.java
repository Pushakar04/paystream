package com.paystream.authorization;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * authorization-service (Phase 7): consumes authorization commands, talks to the acquirer, and
 * replies through its outbox. It owns {@code authorization_db}. Design:
 * docs/phases/phase-07-authorization-saga.md §2.5, §4.2.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class AuthorizationServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AuthorizationServiceApplication.class, args);
    }
}
