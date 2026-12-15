package com.paystream.gateway.auth.revocation;

import static com.paystream.gateway.support.MerchantEventRecords.consumerRecord;
import static com.paystream.gateway.support.MerchantEventRecords.created;
import static com.paystream.gateway.support.MerchantEventRecords.registered;
import static com.paystream.gateway.support.MerchantEventRecords.revoked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.apikey.ApiKeyFormat;
import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventCodec;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RevocationEventsTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final RevocationEvents events = new RevocationEvents(new EventCodec(), meters);
    private final String merchant = PublicIds.newId(IdPrefix.MERCHANT);
    private final String prefix = ApiKeyFormat.generate(ApiKeyMode.TEST).parts().prefix();

    @Test
    void revocationYieldsTheKeyPrefix() {
        assertThat(events.revokedPrefix(consumerRecord(revoked(merchant, prefix)), "g"))
                .contains(prefix);
        assertThat(count("paystream.consumer.processed", "event_type", "api_key.revoked"))
                .isEqualTo(1);
    }

    @Test
    void headersAreOptionalTheBodyDecides() {
        var record =
                consumerRecord(
                        com.paystream.gateway.support.MerchantEventRecords.encode(
                                revoked(merchant, prefix)),
                        Map.of());
        assertThat(events.revokedPrefix(record, "g")).contains(prefix);
    }

    @Test
    void otherTypesAreSkippedByHeaderWithoutDecoding() {
        // An undecodable body with a created header: skipped, not poison, so it was never decoded.
        var record =
                consumerRecord(
                        "not json".getBytes(StandardCharsets.UTF_8),
                        Map.of("event_type", "api_key.created", "event_version", "1"));
        assertThat(events.revokedPrefix(record, "g")).isEmpty();
        assertThat(events.revokedPrefix(consumerRecord(created(merchant, prefix)), "g")).isEmpty();
        assertThat(count("paystream.consumer.skipped", "reason", "not_for_us")).isEqualTo(2);
    }

    @Test
    void otherTypesWithoutHeadersAreSkippedAfterDecoding() {
        var record =
                consumerRecord(
                        com.paystream.gateway.support.MerchantEventRecords.encode(
                                registered(merchant)),
                        Map.of());
        assertThat(events.revokedPrefix(record, "g")).isEmpty();
        assertThat(count("paystream.consumer.skipped", "reason", "not_for_us")).isEqualTo(1);
    }

    @Test
    void anUnknownVersionIsSkippedNotPoison() {
        String v2 =
                new String(
                                com.paystream.gateway.support.MerchantEventRecords.encode(
                                        revoked(merchant, prefix)),
                                StandardCharsets.UTF_8)
                        .replace("\"event_version\":1", "\"event_version\":2");
        var record =
                consumerRecord(
                        v2.getBytes(StandardCharsets.UTF_8),
                        Map.of("event_type", "api_key.revoked", "event_version", "2"));
        assertThat(events.revokedPrefix(record, "g")).isEmpty();
        assertThat(count("paystream.consumer.skipped", "reason", "unknown_type")).isEqualTo(1);
    }

    @Test
    void anUndecodableRevocationIsPoison() {
        var record =
                consumerRecord(
                        "{\"event_type\":\"api_key.revoked\"".getBytes(StandardCharsets.UTF_8),
                        Map.of("event_type", "api_key.revoked"));
        assertThatThrownBy(() -> events.revokedPrefix(record, "g"))
                .isInstanceOf(PoisonEventException.class)
                .hasMessageContaining("not valid JSON");
        var empty = consumerRecord(null, Map.of());
        assertThatThrownBy(() -> events.revokedPrefix(empty, "g"))
                .isInstanceOf(PoisonEventException.class);
    }

    private double count(String name, String tag, String value) {
        var counter = meters.find(name).tag(tag, value).counter();
        return counter == null ? 0 : counter.count();
    }
}
