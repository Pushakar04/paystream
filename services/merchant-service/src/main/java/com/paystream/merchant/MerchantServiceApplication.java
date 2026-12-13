package com.paystream.merchant;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Merchant service: owns merchants, dashboard users, API keys and the security audit log.
 *
 * <p>Phase 1 ships only the skeleton (startup, database connectivity, health, metrics). Business
 * capabilities arrive in Phase 2.
 */
@SpringBootApplication
public class MerchantServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(MerchantServiceApplication.class, args);
    }
}
