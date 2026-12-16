package com.paystream.ledger.api;

import com.paystream.ledger.application.BalanceQuery;
import com.paystream.ledger.application.BalanceQuery.Balance;
import com.paystream.security.Caller;
import java.util.List;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** {@code /v1/balances}: HTTP only; the rules are in {@link BalanceQuery}. */
@RestController
public class BalanceController {

    /**
     * The wire format (snake_case): {@code {"object":"balance","livemode":false,"payable":[…]}}.
     */
    public record BalanceResponse(String object, boolean livemode, List<Amount> payable) {

        public record Amount(String currency, long amount) {}

        static BalanceResponse of(Balance balance) {
            return new BalanceResponse(
                    "balance",
                    balance.livemode(),
                    balance.payable().stream()
                            .map(p -> new Amount(p.currency(), p.amount()))
                            .toList());
        }
    }

    private final BalanceQuery balances;

    public BalanceController(BalanceQuery balances) {
        this.balances = balances;
    }

    @GetMapping("/v1/balances")
    public BalanceResponse get(@AuthenticationPrincipal Caller caller) {
        return BalanceResponse.of(balances.of(caller));
    }
}
