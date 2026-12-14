package com.paystream.payment.infrastructure;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scheduling for every job (expiry sweeper, idempotency purge). On its own, unconditionally:
 * enabling it on one job's conditional class would silently stop the others when that job is
 * switched off.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {}
