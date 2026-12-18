package com.paystream.ledger.support;

import com.paystream.test.containers.MySqlContainerConfig;
import org.springframework.context.annotation.Import;

/**
 * {@link AbstractLedgerKafkaIT} with the usual MySQL container: one context for every ledger IT.
 */
@Import(MySqlContainerConfig.class)
public abstract class AbstractLedgerIT extends AbstractLedgerKafkaIT {}
