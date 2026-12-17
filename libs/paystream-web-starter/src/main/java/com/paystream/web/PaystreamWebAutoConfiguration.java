package com.paystream.web;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;

/**
 * Registers Paystream's web conventions in any servlet-based service that has this starter on the
 * classpath.
 *
 * <p>How auto-configuration works: Spring Boot reads {@code
 * META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports} from every jar
 * and evaluates the listed classes after the application's own configuration. Because of the
 * {@code @ConditionalOnMissingBean} annotations, a service can still replace any bean by declaring
 * its own: convention over configuration, not a straitjacket.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class PaystreamWebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(name = "requestIdFilter")
    public FilterRegistrationBean<RequestIdFilter> requestIdFilter() {
        FilterRegistrationBean<RequestIdFilter> registration =
                new FilterRegistrationBean<>(new RequestIdFilter());
        // Run first, so even errors raised by later filters (security, in Phase 2) carry the ID.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.addUrlPatterns("/*");
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean
    public ProblemDetailsExceptionHandler problemDetailsExceptionHandler(
            ObjectProvider<MeterRegistry> meters) {
        return new ProblemDetailsExceptionHandler(meters.getIfAvailable());
    }
}
