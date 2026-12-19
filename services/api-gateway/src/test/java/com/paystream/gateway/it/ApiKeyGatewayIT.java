package com.paystream.gateway.it;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.gateway.support.AbstractGatewayIT;
import com.paystream.gateway.support.StubMerchantService.KeyInfo;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ApiKeyGatewayIT extends AbstractGatewayIT {

    @Test
    void validKeyIsExchangedForAPassportAndNeverForwarded() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String keyId = PublicIds.newId(IdPrefix.API_KEY);
        String key = newKey(keyId, merchant, null);

        Response r = get("/v1/merchants/me", key);

        assertThat(r.status()).isEqualTo(200);
        String forwardedAuth = r.forwarded("Authorization");
        assertThat(forwardedAuth).startsWith("Bearer ey").doesNotContain(key);
        assertThat(r.raw().body()).doesNotContain(key); // nowhere in what the service received

        // The passport verifies with the gateway's published key and says who called.
        SignedJWT passport = SignedJWT.parse(forwardedAuth.substring(7));
        JWKSet jwks = JWKSet.parse(get("/.well-known/passport-jwks.json", null).raw().body());
        ECKey publicKey = (ECKey) jwks.getKeyByKeyId(passport.getHeader().getKeyID());
        assertThat(passport.verify(new ECDSAVerifier(publicKey))).isTrue();
        JWTClaimsSet c = passport.getJWTClaimsSet();
        assertThat(c.getIssuer()).isEqualTo("paystream-gateway");
        assertThat(c.getAudience()).containsExactly("paystream-services");
        assertThat(c.getStringClaim("typ")).isEqualTo("API_KEY");
        assertThat(c.getSubject()).isEqualTo(keyId);
        assertThat(c.getStringClaim("mer")).isEqualTo(merchant);
        assertThat(c.getStringClaim("mode")).isEqualTo("test");
        assertThat(c.getStringClaim("cip")).isEqualTo("127.0.0.1");
        assertThat(c.getStringClaim("rid")).isEqualTo(r.header("X-Request-Id"));
        assertThat(
                        Duration.between(
                                c.getIssueTime().toInstant(), c.getExpirationTime().toInstant()))
                .isEqualTo(Duration.ofSeconds(60));

        // The gateway called verify with its own SERVICE passport.
        SignedJWT service = SignedJWT.parse(STUB.lastVerifyAuthorization.substring(7));
        assertThat(service.getJWTClaimsSet().getStringClaim("typ")).isEqualTo("SERVICE");
    }

    @Test
    void secondRequestIsServedFromCache() {
        String key =
                newKey(PublicIds.newId(IdPrefix.API_KEY), PublicIds.newId(IdPrefix.MERCHANT), null);

        for (int i = 0; i < 5; i++) {
            assertThat(get("/v1/api-keys", key).status()).isEqualTo(200);
        }
        assertThat(STUB.verifyCalls.get()).isEqualTo(1);
    }

    @Test
    void malformedKeysAreRejectedWithoutAnyBackendCall() {
        String key = ApiKeyFormat.generate(ApiKeyMode.TEST).plaintext();
        String typo =
                key.substring(0, 30) + (key.charAt(30) == 'a' ? 'b' : 'a') + key.substring(31);

        for (String bad : new String[] {typo, "ps_test_nope", "ps_live_" + "x".repeat(62)}) {
            Response r = get("/v1/api-keys", bad);
            assertThat(r.status()).isEqualTo(401);
            assertThat(r.code()).isEqualTo("AUTHENTICATION_FAILED");
            assertThat(r.header("Content-Type")).startsWith("application/problem+json");
        }
        assertThat(STUB.verifyCalls.get()).isZero();
    }

    @Test
    void knownPrefixWithWrongSecretIsRejectedFromTheSharedCache() {
        ApiKeyFormat.GeneratedKey real = ApiKeyFormat.generate(ApiKeyMode.TEST);
        STUB.registerKey(real.plaintext(), info(null));
        assertThat(get("/v1/api-keys", real.plaintext()).status()).isEqualTo(200);

        // Same (public) prefix, someone else's guess at the secret, valid checksum.
        String forged = forgeWithPrefix(real.parts().prefix());
        assertThat(get("/v1/api-keys", forged).status()).isEqualTo(401);

        assertThat(STUB.verifyCalls.get()).isEqualTo(1); // decided by the L2 verifier, no call
        assertThat(get("/v1/api-keys", real.plaintext()).status()).isEqualTo(200); // not poisoned
    }

    @Test
    void rejectedKeysAreRememberedBriefly() {
        String unknown = ApiKeyFormat.generate(ApiKeyMode.TEST).plaintext();

        for (int i = 0; i < 5; i++) {
            assertThat(get("/v1/api-keys", unknown).status()).isEqualTo(401);
        }
        assertThat(STUB.verifyCalls.get()).isEqualTo(1);
    }

    @Test
    void rotatedKeyStopsAtItsExpiryEvenWhenCached() throws Exception {
        ApiKeyFormat.GeneratedKey key = ApiKeyFormat.generate(ApiKeyMode.TEST);
        STUB.registerKey(key.plaintext(), info(Instant.now().plusMillis(1_500)));
        assertThat(get("/v1/api-keys", key.plaintext()).status()).isEqualTo(200);

        Thread.sleep(1_700);

        assertThat(get("/v1/api-keys", key.plaintext()).status()).isEqualTo(401);
    }

    @Test
    void merchantServiceDownMeans503ForUncachedKeysButCachedKeysKeepWorking() {
        String cached =
                newKey(PublicIds.newId(IdPrefix.API_KEY), PublicIds.newId(IdPrefix.MERCHANT), null);
        assertThat(get("/v1/api-keys", cached).status()).isEqualTo(200);

        STUB.down = true;
        String uncached =
                newKey(PublicIds.newId(IdPrefix.API_KEY), PublicIds.newId(IdPrefix.MERCHANT), null);

        Response r = get("/v1/api-keys", uncached);
        assertThat(r.status()).isEqualTo(503);
        assertThat(r.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(get("/v1/api-keys", cached).status()).isEqualTo(200);
        // An outage is not remembered as "invalid": once it's back, the key works.
        STUB.down = false;
        assertThat(get("/v1/api-keys", uncached).status()).isEqualTo(200);
    }

    @Test
    void paymentsAreRoutedWithAPassportAndTheIdempotencyKeyIntact() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String key = newKey(PublicIds.newId(IdPrefix.API_KEY), merchant, null);

        Response created =
                send(
                        "POST",
                        "/v1/payments",
                        Map.of("Authorization", "Bearer " + key, "Idempotency-Key", "order-42"));
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.body().path("path").asString()).isEqualTo("/v1/payments");
        assertThat(created.forwarded("Idempotency-Key")).isEqualTo("order-42");
        SignedJWT passport = SignedJWT.parse(created.forwarded("Authorization").substring(7));
        assertThat(passport.getJWTClaimsSet().getStringClaim("mer")).isEqualTo(merchant);

        Response cancel =
                send("POST", "/v1/payments/pay_x/cancel", Map.of("Authorization", "Bearer " + key));
        assertThat(cancel.body().path("path").asString()).isEqualTo("/v1/payments/pay_x/cancel");

        // Protected: no credential never reaches payment-service.
        assertThat(send("POST", "/v1/payments", Map.of()).status()).isEqualTo(401);
        // Path matching is exact: a lookalike prefix is not routed.
        assertThat(get("/v1/paymentsx", key).status()).isEqualTo(404);
    }

    @Test
    void refundsAreRoutedToPaymentService() throws Exception {
        String key =
                newKey(PublicIds.newId(IdPrefix.API_KEY), PublicIds.newId(IdPrefix.MERCHANT), null);

        Response created =
                send(
                        "POST",
                        "/v1/payments/pay_x/refunds",
                        Map.of("Authorization", "Bearer " + key, "Idempotency-Key", "rma-77"));
        assertThat(created.body().path("path").asString()).isEqualTo("/v1/payments/pay_x/refunds");
        assertThat(created.forwarded("Idempotency-Key")).isEqualTo("rma-77");
        assertThat(get("/v1/refunds/re_x", key).body().path("path").asString())
                .isEqualTo("/v1/refunds/re_x");

        assertThat(get("/v1/refunds/re_x", null).status()).isEqualTo(401);
    }

    @Test
    void balancesAreRoutedForGetOnly() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String key = newKey(PublicIds.newId(IdPrefix.API_KEY), merchant, null);

        Response balances = get("/v1/balances", key);
        assertThat(balances.status()).isEqualTo(200);
        assertThat(balances.body().path("path").asString()).isEqualTo("/v1/balances");
        SignedJWT passport = SignedJWT.parse(balances.forwarded("Authorization").substring(7));
        assertThat(passport.getJWTClaimsSet().getStringClaim("mer")).isEqualTo(merchant);

        assertThat(get("/v1/balances", null).status()).isEqualTo(401);
        // Read-only: nothing else is routed to the ledger.
        assertThat(send("POST", "/v1/balances", Map.of("Authorization", "Bearer " + key)).status())
                .isEqualTo(404);
        assertThat(get("/v1/balances/x", key).status()).isEqualTo(404);
    }

    /**
     * Phase 12: the payment list and reports go to reporting-service (the read model); one payment
     * and every write stay on payment-service. The reporting URL uses another host name for the
     * same stub, so the forwarded Host header says which backend a request reached.
     */
    @Test
    void listsAndReportsAreRoutedToReportingAndEverythingElseToPayments() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String key = newKey(PublicIds.newId(IdPrefix.API_KEY), merchant, null);
        String reportingHost = reportingUrl().substring("http://".length());

        Response list = get("/v1/payments?limit=5", key);
        assertThat(list.status()).isEqualTo(200);
        assertThat(list.body().path("path").asString()).isEqualTo("/v1/payments");
        assertThat(list.forwarded("Host")).isEqualTo(reportingHost);
        SignedJWT passport = SignedJWT.parse(list.forwarded("Authorization").substring(7));
        assertThat(passport.getJWTClaimsSet().getStringClaim("mer")).isEqualTo(merchant);

        Response summary = get("/v1/reports/summary", key);
        assertThat(summary.forwarded("Host")).isEqualTo(reportingHost);

        assertThat(get("/v1/payments/pay_x", key).forwarded("Host")).isNotEqualTo(reportingHost);
        Response create =
                send(
                        "POST",
                        "/v1/payments",
                        Map.of("Authorization", "Bearer " + key, "Idempotency-Key", "k-12"));
        assertThat(create.body().path("path").asString()).isEqualTo("/v1/payments");
        assertThat(create.forwarded("Host")).isNotEqualTo(reportingHost);

        assertThat(get("/v1/payments", null).status()).isEqualTo(401);
        assertThat(get("/v1/reports/summary", null).status()).isEqualTo(401);
        // Reports are read-only.
        assertThat(
                        send(
                                        "POST",
                                        "/v1/reports/summary",
                                        Map.of("Authorization", "Bearer " + key))
                                .status())
                .isEqualTo(404);
    }

    /** Phase 10: webhook management and the delivery log go to notification-service. */
    @Test
    void webhookPathsAreRoutedWithAPassport() throws Exception {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        String key = newKey(PublicIds.newId(IdPrefix.API_KEY), merchant, null);

        for (String path :
                new String[] {
                    "/v1/webhook-endpoints",
                    "/v1/webhook-endpoints/whe_x/rotate-secret",
                    "/v1/events/evt_x/deliveries",
                    "/v1/webhook-deliveries/whd_x/redeliver"
                }) {
            Response r = get(path, key);
            assertThat(r.status()).as(path).isEqualTo(200);
            assertThat(r.body().path("path").asString()).isEqualTo(path);
            SignedJWT passport = SignedJWT.parse(r.forwarded("Authorization").substring(7));
            assertThat(passport.getJWTClaimsSet().getStringClaim("mer")).isEqualTo(merchant);
        }
        assertThat(get("/v1/webhook-endpoints", null).status()).isEqualTo(401);
        // "/v1/events/**" also matches "/v1/events" (** matches zero segments): forwarded, and
        // notification-service answers its own 404. A path outside the route is the gateway's 404.
        assertThat(get("/v1/webhooks", key).status()).isEqualTo(404);
    }

    private static String newKey(String keyId, String merchantId, Instant expiresAt) {
        String key = ApiKeyFormat.generate(ApiKeyMode.TEST).plaintext();
        STUB.registerKey(key, new KeyInfo(keyId, merchantId, "test", expiresAt));
        return key;
    }

    private static KeyInfo info(Instant expiresAt) {
        return new KeyInfo(
                PublicIds.newId(IdPrefix.API_KEY),
                PublicIds.newId(IdPrefix.MERCHANT),
                "test",
                expiresAt);
    }

    /**
     * A checksum-valid key reusing a given prefix. CRC32 is a public algorithm, so an attacker can
     * do exactly this: the checksum stops typos, not people.
     */
    private static String forgeWithPrefix(String prefix) {
        String body =
                "ps_test_" + prefix + "_" + ApiKeyFormat.generate(ApiKeyMode.TEST).parts().secret();
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(body.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        long value = crc.getValue() & ((1L << 30) - 1);
        char[] out = new char[6];
        for (int i = 5; i >= 0; i--) {
            out[i] = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".charAt((int) (value & 31));
            value >>>= 5;
        }
        String key = body + new String(out);
        assertThat(ApiKeyFormat.parse(key)).isPresent();
        return key;
    }
}
