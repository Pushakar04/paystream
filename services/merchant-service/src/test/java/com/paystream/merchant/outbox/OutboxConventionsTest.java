package com.paystream.merchant.outbox;

import com.paystream.test.outbox.OutboxConventions;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class OutboxConventionsTest {

    @Test
    void theMigrationIsTheCanonicalOutboxDdl() {
        OutboxConventions.assertMigrationIsCanonical("db/migration/V6__outbox.sql");
    }

    @Test
    void businessCodeNeverPublishesToKafkaDirectly() {
        OutboxConventions.assertNoDirectPublishing(Path.of("src/main/java"));
    }
}
