package com.paystream.notification.config;

import com.paystream.notification.endpoint.AddressResolver;
import com.paystream.notification.endpoint.UrlPolicy;
import com.paystream.notification.secret.SecretCipher;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ServiceConfig {

    private static final Logger log = LoggerFactory.getLogger(ServiceConfig.class);

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Fails startup when the key is missing or not 32 bytes: nothing could be signed. */
    @Bean
    SecretCipher secretCipher(WebhookProperties props) {
        return new SecretCipher(props.secrets().key(), props.secrets().keyId());
    }

    @Bean
    AddressResolver addressResolver() {
        return AddressResolver.system();
    }

    @Bean
    UrlPolicy urlPolicy(AddressResolver resolver, WebhookProperties props) {
        if (props.allowInsecureLocalUrls()) {
            log.warn(
                    "paystream.webhooks.allow-insecure-local-urls is ON: test-mode endpoints may"
                            + " use http://localhost. This must never be enabled outside local"
                            + " development.");
        }
        return new UrlPolicy(resolver, props.allowInsecureLocalUrls());
    }
}
