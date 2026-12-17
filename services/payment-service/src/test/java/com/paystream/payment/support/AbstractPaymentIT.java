package com.paystream.payment.support;

import com.paystream.test.containers.MySqlContainerConfig;
import com.paystream.test.containers.RedisContainerConfig;
import org.springframework.context.annotation.Import;

/**
 * Base for payment-service integration tests: real MySQL (Testcontainers, READ COMMITTED like
 * production) and Redis, plus everything in {@link AbstractPaymentHttpIT}. One shared context:
 * tests never assume an empty database, each uses fresh merchant ids.
 */
@Import({MySqlContainerConfig.class, RedisContainerConfig.class})
public abstract class AbstractPaymentIT extends AbstractPaymentHttpIT {}
