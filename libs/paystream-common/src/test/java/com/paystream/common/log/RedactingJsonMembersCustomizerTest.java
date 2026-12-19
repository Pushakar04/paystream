package com.paystream.common.log;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JsonWriter;

/** The customizer reaches every value: top level, map entries, nested maps, lists, objects. */
class RedactingJsonMembersCustomizerTest {

    private static final String TOKEN = "pso_alice_TEST-ONLY_x9Kq2mZr7vYp4LbN8wTc3HsJd6Fg1Ae_5";

    record Event(String message, Map<String, Object> mdc, Object detail, int status) {}

    @Test
    void everyValueIsRedacted() {
        JsonWriter<Event> writer =
                JsonWriter.of(members -> {
                    members.add("message", Event::message);
                    members.add("detail", Event::detail);
                    members.add("status", Event::status);
                    members.add().as(Event::mdc).usingPairs(Map::forEach);
                    new RedactingJsonMembersCustomizer().customize(cast(members));
                });
        Map<String, Object> mdc = new LinkedHashMap<>();
        mdc.put("request_id", "req_01MA7NQMK1EJEAHZAWRBE6B60V");
        mdc.put("audit.request", "POST /x Bearer " + TOKEN);
        mdc.put("nested", Map.of("email", "jane@example.com"));
        mdc.put("list", List.of("rt_TEST-ONLY_x9Kq2mZr7vYp4LbN8wTc3Hs", 42));

        String json =
                writer.writeToString(new Event("refused " + TOKEN, mdc, "detail " + TOKEN, 401));

        assertThat(json)
                .doesNotContain("TEST-ONLY")
                .doesNotContain("jane@")
                .contains("\"message\":\"refused pso_alice_[redacted]\"")
                .contains("\"detail\":\"detail pso_alice_[redacted]\"")
                .contains("\"status\":401")
                .contains("\"request_id\":\"req_01MA7NQMK1EJEAHZAWRBE6B60V\"")
                .contains("j[redacted]@example.com")
                .contains("rt_[redacted]")
                .contains("42");
    }

    @SuppressWarnings("unchecked")
    private static <T> JsonWriter.Members<Object> cast(JsonWriter.Members<T> members) {
        return (JsonWriter.Members<Object>) (JsonWriter.Members<?>) members;
    }
}
