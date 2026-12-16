package com.paystream.payment.inbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** The inbox library's contract: each consumer copies its DDL verbatim (Phase 7 §2.8, P7-4). */
class InboxMigrationTest {

    @Test
    void theMigrationIsTheCanonicalInboxDdl() throws IOException {
        assertThat(read("db/migration/V6__inbox.sql"))
                .isEqualTo(read("paystream-inbox/mysql/inbox.sql"));
    }

    private static String read(String resource) throws IOException {
        try (InputStream in =
                Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as(resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
