package com.paystream.notification.delivery;

import com.paystream.notification.config.WebhookProperties;
import com.paystream.notification.endpoint.AddressResolver;
import com.paystream.notification.endpoint.UrlPolicy;
import com.paystream.notification.infrastructure.DeliveryStore;
import com.paystream.notification.secret.SecretCipher;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Wiring of the delivery side (design §2.5–§2.8). */
@Configuration(proxyBeanMethods = false)
class DeliveryConfig {

    /**
     * The two HTTP clients. {@code local} exists only with the local exception on (local profile):
     * it serves {@code http://localhost} receivers of test-mode endpoints and nothing else.
     */
    record WebhookClients(WebhookHttpClient strict, WebhookHttpClient local)
            implements AutoCloseable {
        @Override
        public void close() throws IOException {
            strict.close();
            if (local != null) {
                local.close();
            }
        }
    }

    @Bean
    DeliveryWake deliveryWake() {
        return new DeliveryWake();
    }

    @Bean
    RetrySchedule retrySchedule(WebhookProperties props) {
        return new RetrySchedule(props.retrySchedule(), props.jitter());
    }

    @Bean
    HostLimiter hostLimiter(WebhookProperties props) {
        return new HostLimiter(props.http().perHost(), props.http().total());
    }

    @Bean(destroyMethod = "close")
    WebhookClients webhookClients(AddressResolver resolver, WebhookProperties props) {
        return new WebhookClients(
                client(new SafeDnsResolver(resolver, false), props),
                props.allowInsecureLocalUrls()
                        ? client(new SafeDnsResolver(resolver, true), props)
                        : null);
    }

    private static WebhookHttpClient client(SafeDnsResolver dns, WebhookProperties props) {
        return new WebhookHttpClient(
                dns, props.http().connectTimeout(), props.http().timeout(), props.http().total());
    }

    @Bean
    DeliveryWorker deliveryWorker(
            DeliveryStore store,
            PlatformTransactionManager txManager,
            SecretCipher cipher,
            UrlPolicy urls,
            WebhookClients clients,
            HostLimiter limiter,
            RetrySchedule schedule,
            MeterRegistry meters,
            Clock clock) {
        return new DeliveryWorker(
                store,
                new TransactionTemplate(txManager),
                cipher,
                urls,
                clients.strict(),
                clients.local(),
                limiter,
                schedule,
                meters,
                clock);
    }

    @Bean
    DeliveryScheduler deliveryScheduler(
            DeliveryStore store,
            DeliveryWorker worker,
            HostLimiter limiter,
            RetrySchedule schedule,
            DeliveryWake wake,
            PlatformTransactionManager txManager,
            WebhookProperties props,
            MeterRegistry meters,
            Clock clock) {
        return new DeliveryScheduler(
                store,
                worker,
                limiter,
                schedule,
                wake,
                new TransactionTemplate(txManager),
                props,
                meters,
                clock);
    }
}
