package com.paystream.reporting.support;

import com.paystream.test.containers.MySqlContainerConfig;
import org.springframework.context.annotation.Import;

/** {@link AbstractReportingKafkaIT} with the usual MySQL container: one context for these ITs. */
@Import(MySqlContainerConfig.class)
public abstract class AbstractReportingIT extends AbstractReportingKafkaIT {}
