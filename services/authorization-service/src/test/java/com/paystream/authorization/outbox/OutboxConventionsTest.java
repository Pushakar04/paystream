package com.paystream.authorization.outbox;

import com.paystream.test.outbox.OutboxConventions;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class OutboxConventionsTest {

    @Test
    void theMigrationIsTheCanonicalOutboxDdl() {
        OutboxConventions.assertMigrationIsCanonical("db/migration/V2__outbox.sql");
    }

    @Test
    void businessCodeNeverPublishesToKafkaDirectly() {
        OutboxConventions.assertNoDirectPublishing(Path.of("src/main/java"));
    }
}
