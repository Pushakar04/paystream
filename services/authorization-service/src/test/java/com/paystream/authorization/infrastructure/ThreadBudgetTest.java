package com.paystream.authorization.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.authorization.acquirer.ResilienceProperties;
import java.time.Duration;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;

/**
 * P11-5 and P15-13: inquiries never take every consumer thread; the shipped budget fits the topic.
 */
class ThreadBudgetTest {

    @Test
    void aBulkheadBelowTheConcurrencyIsAccepted() {
        assertThatCode(() -> ThreadBudget.check(consumer(12), resilience(6)))
                .doesNotThrowAnyException();
        assertThatCode(() -> ThreadBudget.check(consumer(12), resilience(11)))
                .doesNotThrowAnyException();
    }

    @Test
    void aBulkheadThatCouldTakeEveryThreadIsRefused() {
        assertThatThrownBy(() -> ThreadBudget.check(consumer(4), resilience(4)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("inquiry-bulkhead (4)")
                .hasMessageContaining("concurrency (4)");
        assertThatThrownBy(() -> ThreadBudget.check(consumer(4), resilience(6)))
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * The shipped application.yml: operations keep at least half of the threads (P11-5), and there
     * are no more threads than the command topic has partitions (a thread without a partition
     * idles).
     */
    @Test
    void theShippedBudgetKeepsHalfForOperationsAndFitsThePartitions() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties shipped = yaml.getObject();
        int concurrency =
                Integer.parseInt(
                        shipped.getProperty("paystream.authorization.consumer.concurrency"));
        int bulkhead =
                Integer.parseInt(
                        shipped.getProperty("paystream.acquirer.resilience.inquiry-bulkhead"));

        assertThat(bulkhead * 2).isLessThanOrEqualTo(concurrency);
        assertThat(concurrency).isLessThanOrEqualTo(CommandTopics.SOURCE.partitions());
    }

    private static ConsumerProperties consumer(int concurrency) {
        return new ConsumerProperties(
                true, concurrency, Duration.ofMillis(200), Duration.ofSeconds(5));
    }

    private static ResilienceProperties resilience(int bulkhead) {
        ResilienceProperties.Breaker breaker =
                new ResilienceProperties.Breaker(
                        20, 10, 50f, Duration.ofSeconds(2), 80f, Duration.ofSeconds(30), 5);
        return new ResilienceProperties(breaker, breaker, bulkhead, 1);
    }
}
