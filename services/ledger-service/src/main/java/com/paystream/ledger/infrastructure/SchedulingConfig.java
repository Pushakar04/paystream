package com.paystream.ledger.infrastructure;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Scheduling for every job, on its own and unconditionally: enabling it on one job's conditional
 * class would silently stop the others when that job is switched off.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class SchedulingConfig {}
