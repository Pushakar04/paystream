package com.paystream.payment.api;

import com.paystream.payment.application.PaymentProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class WebConfig {

    @Bean
    FilterRegistrationBean<RequestBodyLimitFilter> requestBodyLimitFilter(
            PaymentProperties properties) {
        var registration =
                new FilterRegistrationBean<>(
                        new RequestBodyLimitFilter(properties.maxRequestBody().toBytes()));
        registration.addUrlPatterns("/v1/*");
        return registration;
    }
}
