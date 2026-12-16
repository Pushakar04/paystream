package com.paystream.ledger.application;

import com.paystream.ledger.domain.FeeSchedule;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code paystream.ledger.*}.
 *
 * @param feeRateBps the platform fee in basis points, 0-10,000 (P8-6). Read when an entry is
 *     posted: a message replayed after a rate change is posted at the new rate (design §2.5)
 */
@ConfigurationProperties("paystream.ledger")
public record LedgerProperties(@DefaultValue("200") int feeRateBps) {

    public LedgerProperties {
        new FeeSchedule(feeRateBps); // fail at startup, not at the first posting
    }

    public FeeSchedule fees() {
        return new FeeSchedule(feeRateBps);
    }
}
