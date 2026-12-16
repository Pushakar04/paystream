package com.paystream.events.ledger;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.events.Fields;
import java.util.regex.Pattern;

/**
 * One line of a published journal entry.
 *
 * @param account the account's code, e.g. {@code merchant_payable:mer_...:INR:test}
 * @param amount minor units, always positive; the direction carries the sign
 */
public record LedgerLine(
        @JsonProperty(required = true) String account,
        @JsonProperty(required = true) LedgerDirection direction,
        @JsonProperty(required = true) long amount) {

    static final Pattern ACCOUNT =
            Pattern.compile(
                    "^[a-z][a-z_]{1,39}:(mer_[0-7][0-9A-HJKMNP-TV-Z]{25}:)?[A-Z]{3}:(test|live)$");

    public LedgerLine {
        Fields.required(account, "account");
        if (!ACCOUNT.matcher(account).matches()) {
            throw new IllegalArgumentException(
                    "account must be <type>:[mer_...:]<CUR>:<test|live>, was " + account);
        }
        Fields.required(direction, "direction");
        Fields.positiveAmount(amount, "amount");
    }
}
