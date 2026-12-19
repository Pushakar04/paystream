package com.paystream.gateway.config;

import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * The public API surface. Anything not listed here gets 404: there is deliberately no catch-all
 * route, so services' {@code /internal/**} and {@code /actuator/**} are unreachable from outside.
 *
 * <p>Each route carries two pieces of metadata read by the gateway filters:
 *
 * <ul>
 *   <li>{@value #ACCESS}: {@value #PUBLIC} (no credential; an ANONYMOUS passport is sent) or
 *       {@value #PROTECTED} (an API key or a user access token is required).
 *   <li>{@value #RATE_LIMIT}: the name of a policy under {@code paystream.gateway.rate-limits}.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class RoutesConfig {

    public static final String ACCESS = "access";
    public static final String PUBLIC = "public";
    public static final String PROTECTED = "protected";
    public static final String RATE_LIMIT = "rate-limit";

    @Bean
    RouteLocator routes(RouteLocatorBuilder builder, GatewayProperties properties) {
        String merchant = properties.merchantServiceUrl().toString();
        String payment = properties.paymentServiceUrl().toString();
        String ledger = properties.ledgerServiceUrl().toString();
        String notification = properties.notificationServiceUrl().toString();
        String reporting = properties.reportingServiceUrl().toString();
        return builder.routes()
                .route(
                        "merchant-register",
                        r ->
                                r.path("/v1/merchants")
                                        .and()
                                        .method(HttpMethod.POST)
                                        .metadata(ACCESS, PUBLIC)
                                        .metadata(RATE_LIMIT, "auth-ip")
                                        .uri(merchant))
                .route(
                        "merchant-auth",
                        r ->
                                r.path("/v1/auth/**")
                                        .and()
                                        .method(HttpMethod.POST)
                                        .metadata(ACCESS, PUBLIC)
                                        .metadata(RATE_LIMIT, "auth-ip")
                                        .uri(merchant))
                .route(
                        "merchant-dashboard",
                        r ->
                                r.path(
                                                "/v1/merchants/me",
                                                "/v1/merchants/me/**",
                                                "/v1/api-keys",
                                                "/v1/api-keys/**",
                                                "/v1/audit-events",
                                                "/v1/audit-events/**")
                                        .metadata(ACCESS, PROTECTED)
                                        .metadata(RATE_LIMIT, "dashboard")
                                        .uri(merchant))
                .route(
                        // Phase 12 (CQRS): the payment LIST and reports are read from the read
                        // model. Declared before "payments" so it wins for GET /v1/payments; one
                        // payment (GET /v1/payments/{id}) and every write stay on payment-service.
                        "reporting",
                        r ->
                                r.path("/v1/payments", "/v1/reports/**")
                                        .and()
                                        .method(HttpMethod.GET)
                                        .metadata(ACCESS, PROTECTED)
                                        .metadata(RATE_LIMIT, "reporting")
                                        .uri(reporting))
                .route(
                        "payments",
                        r ->
                                r.path("/v1/payments", "/v1/payments/**", "/v1/refunds/**")
                                        .metadata(ACCESS, PROTECTED)
                                        .metadata(RATE_LIMIT, "payments")
                                        .uri(payment))
                .route(
                        "balances", // read-only; its own bucket, so polling can't eat payments'
                        r ->
                                r.path("/v1/balances")
                                        .and()
                                        .method(HttpMethod.GET)
                                        .metadata(ACCESS, PROTECTED)
                                        .metadata(RATE_LIMIT, "balances")
                                        .uri(ledger))
                .route(
                        "webhooks", // Phase 10: endpoints, events, delivery log, redelivery
                        r ->
                                r.path(
                                                "/v1/webhook-endpoints",
                                                "/v1/webhook-endpoints/**",
                                                "/v1/events/**",
                                                "/v1/webhook-deliveries/**")
                                        .metadata(ACCESS, PROTECTED)
                                        .metadata(RATE_LIMIT, "webhooks")
                                        .uri(notification))
                .build();
    }
}
