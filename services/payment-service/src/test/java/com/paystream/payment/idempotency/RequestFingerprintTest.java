package com.paystream.payment.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class RequestFingerprintTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static String fp(String method, String path, String body) {
        return RequestFingerprint.of(method, path, body == null ? null : JSON.readTree(body));
    }

    private static final String BODY =
            "{\"amount\":100,\"currency\":\"INR\",\"metadata\":{\"a\":\"1\",\"b\":\"2\"},"
                    + "\"tags\":[\"x\",\"y\"]}";

    @Test
    void propertyOrderAndWhitespaceDoNotMatter() {
        String reordered =
                "{ \"tags\" : [\"x\",\"y\"],\n \"metadata\": {\"b\":\"2\", \"a\":\"1\"},"
                        + " \"currency\":\"INR\", \"amount\": 100 }";
        assertThat(fp("POST", "/v1/payments", reordered))
                .isEqualTo(fp("POST", "/v1/payments", BODY));
    }

    @Test
    void nullIsTheSameAsAbsent() {
        assertThat(fp("POST", "/p", "{\"amount\":100,\"description\":null}"))
                .isEqualTo(fp("POST", "/p", "{\"amount\":100}"));
        // No body at all is the same request as an empty object (cancel with optional body).
        assertThat(fp("POST", "/p", null)).isEqualTo(fp("POST", "/p", "{}"));
        assertThat(fp("POST", "/p", "{\"cancellation_reason\":null}"))
                .isEqualTo(fp("POST", "/p", null));
    }

    @Test
    void anyMeaningfulDifferenceChangesTheHash() {
        String base = fp("POST", "/v1/payments", BODY);
        assertThat(fp("POST", "/v1/payments", BODY.replace("100", "1000"))).isNotEqualTo(base);
        assertThat(fp("POST", "/v1/payments", BODY.replace("INR", "USD"))).isNotEqualTo(base);
        assertThat(fp("POST", "/v1/payments", BODY.replace("[\"x\",\"y\"]", "[\"y\",\"x\"]")))
                .as("array order is meaningful")
                .isNotEqualTo(base);
        assertThat(fp("POST", "/v1/payments/pay_1/cancel", BODY)).isNotEqualTo(base);
        assertThat(fp("PUT", "/v1/payments", BODY)).isNotEqualTo(base);
        assertThat(fp("POST", "/v1/payments", BODY.replace("\"1\"", "1")))
                .as("string \"1\" vs number 1")
                .isNotEqualTo(base);
    }

    @Test
    void anExplicitDefaultIsADifferentRequest() {
        // Conservative on purpose (design §2.5): at worst a 422, never a wrong replay.
        assertThat(fp("POST", "/p", "{\"amount\":100,\"capture_method\":\"AUTOMATIC\"}"))
                .isNotEqualTo(fp("POST", "/p", "{\"amount\":100}"));
    }

    @Test
    void separatorsCannotBeForgedAcrossFields() {
        // A path containing a newline must not collide with a different method/path split.
        assertThat(fp("POST", "/a\nb", "{}")).isNotEqualTo(fp("POST\n/a", "b", "{}"));
    }

    @Test
    void stringsAreEscapedNotConcatenated() {
        JsonNode tricky = JSON.readTree("{\"a\":\"x\\\",\\\"b\\\":\\\"y\"}");
        JsonNode twoFields = JSON.readTree("{\"a\":\"x\",\"b\":\"y\"}");
        assertThat(RequestFingerprint.of("POST", "/p", tricky))
                .isNotEqualTo(RequestFingerprint.of("POST", "/p", twoFields));
    }

    @Test
    void isLowercaseHexSha256() {
        assertThat(fp("POST", "/p", "{}")).matches("^[0-9a-f]{64}$");
    }
}
