package com.paystream.test.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Checks every producing service runs for the outbox rules (Phase 6 design §2.3, §4.1). */
public final class OutboxConventions {

    public static final String CANONICAL_DDL = "paystream-outbox/mysql/outbox.sql";

    /** Ways to reach Kafka directly. Business code must use the outbox instead (P6-4). */
    private static final Pattern DIRECT_PUBLISHING =
            Pattern.compile("\\b(KafkaTemplate|KafkaProducer|StreamBridge)\\b");

    private OutboxConventions() {}

    /**
     * The service's migration must be a verbatim copy of the library's canonical DDL (line endings
     * aside), so the relay's SQL meets the table it was tested against.
     */
    public static void assertMigrationIsCanonical(String migrationResource) {
        assertThat(normalized(read(migrationResource)))
                .as("%s must be a copy of %s", migrationResource, CANONICAL_DDL)
                .isEqualTo(normalized(read(CANONICAL_DDL)));
    }

    /** No main source file may publish to Kafka itself: only the outbox relay does. */
    public static void assertNoDirectPublishing(Path mainJavaSources) {
        try (Stream<Path> files = Files.walk(mainJavaSources)) {
            List<Path> offenders =
                    files.filter(p -> p.toString().endsWith(".java"))
                            .filter(p -> DIRECT_PUBLISHING.matcher(content(p)).find())
                            .toList();
            assertThat(offenders)
                    .as("Business code publishes through OutboxWriter, never directly to Kafka")
                    .isEmpty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String content(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(String resource) {
        try (InputStream in =
                Thread.currentThread().getContextClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new AssertionError("missing on the classpath: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String normalized(String sql) {
        return sql.replace("\r\n", "\n").strip();
    }
}
