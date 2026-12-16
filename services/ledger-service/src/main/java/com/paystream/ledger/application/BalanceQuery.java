package com.paystream.ledger.application;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.ledger.infrastructure.BalanceStore;
import com.paystream.ledger.infrastructure.BalanceStore.Payable;
import com.paystream.security.Caller;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code GET /v1/balances} (design §5.1): what the platform owes the calling merchant, in the
 * calling key's mode.
 *
 * <p>API keys only, like creating a payment: a dashboard user gets 403 until the dashboard work
 * decides which roles may see money. The mode comes from the key, never from a parameter, so a test
 * key can't read live balances (§2.4).
 *
 * <p>Eventually consistent: a capture appears once the ledger has consumed it.
 */
@Service
public class BalanceQuery {

    public record Balance(boolean livemode, List<Payable> payable) {}

    private final BalanceStore balances;

    public BalanceQuery(BalanceStore balances) {
        this.balances = balances;
    }

    @Transactional(readOnly = true)
    public Balance of(Caller caller) {
        caller.requireApiKey();
        boolean livemode = caller.mode() == ApiKeyMode.LIVE;
        return new Balance(livemode, balances.payable(caller.merchantId(), livemode));
    }
}
