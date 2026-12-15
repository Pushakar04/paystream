package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class OutboxAutoConfigurationTest {

    private final ApplicationContextRunner runner =
            new ApplicationContextRunner()
                    .withConfiguration(
                            AutoConfigurations.of(
                                    KafkaAutoConfiguration.class, OutboxAutoConfiguration.class))
                    .withPropertyValues(
                            "spring.kafka.bootstrap-servers=localhost:1",
                            "paystream.outbox.instance-id=test",
                            // the context starts the runtime: keep its lease attempts off the mock
                            // DataSource
                            "paystream.outbox.lease-attempt-interval=1h",
                            "paystream.outbox.lease-ttl=3h");

    @Test
    void withoutADataSourceNothingIsConfigured() {
        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(OutboxWriter.class));
    }

    @Test
    void theWriterAndTheRelayAreThereByDefault() {
        runner.withBean(DataSource.class, () -> mock(DataSource.class))
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OutboxWriter.class);
                    assertThat(ctx).hasSingleBean(OutboxRuntime.class);
                    assertThat(ctx.getBean(OutboxRuntime.class).isRunning()).isTrue();
                });
    }

    @Test
    void disablingTheRelayKeepsTheWriter() {
        // Chaos test (design §6.2): this instance still writes events but never sends them.
        runner.withBean(DataSource.class, () -> mock(DataSource.class))
                .withPropertyValues("paystream.outbox.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(OutboxWriter.class);
                    assertThat(ctx).doesNotHaveBean(OutboxRelay.class);
                    assertThat(ctx).doesNotHaveBean(OutboxRuntime.class);
                });
    }

    @Test
    void invalidSettingsFailStartup() {
        runner.withBean(DataSource.class, () -> mock(DataSource.class))
                .withPropertyValues("paystream.outbox.batch-size=0")
                .run(ctx -> assertThat(ctx).hasFailed());
    }
}
