package com.paystream.ledger.domain;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Which account, without a database id: one account per (type, owner, currency, mode) (P8-2, P8-3).
 * The code is its unique, human-readable name:
 *
 * <pre>
 * acquirer_receivable:INR:test
 * merchant_payable:mer_01J…:INR:live
 * </pre>
 *
 * <p>The mode is part of the identity so test money and real money never share an account (design
 * §2.4).
 *
 * @param merchantId the owner's {@code mer_...} id for merchant accounts; null for platform ones
 */
public record AccountKey(AccountType type, String merchantId, String currency, boolean livemode) {

    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    public AccountKey {
        Objects.requireNonNull(type, "type");
        if (type.ownerType() == OwnerType.MERCHANT) {
            PublicIds.decode(IdPrefix.MERCHANT, merchantId); // throws on a malformed id
        } else if (merchantId != null) {
            throw new LedgerViolation(type + " is a platform account: it has no merchant");
        }
        currency = currency(currency);
    }

    public static AccountKey platform(AccountType type, String currency, boolean livemode) {
        return new AccountKey(type, null, currency, livemode);
    }

    public static AccountKey merchant(
            AccountType type, String merchantId, String currency, boolean livemode) {
        return new AccountKey(type, merchantId, currency, livemode);
    }

    /** Upper-case ISO 4217 shape. Which currencies are allowed is payment-service's decision. */
    static String currency(String currency) {
        if (currency == null || !CURRENCY.matcher(currency).matches()) {
            throw new LedgerViolation("currency must be an upper-case ISO 4217 code: " + currency);
        }
        return currency;
    }

    public String code() {
        String mode = livemode ? "live" : "test";
        return merchantId == null
                ? type.code() + ":" + currency + ":" + mode
                : type.code() + ":" + merchantId + ":" + currency + ":" + mode;
    }

    /** The owner's UUID ({@code accounts.owner_id}); null for platform accounts. */
    public UUID ownerId() {
        return merchantId == null ? null : PublicIds.decode(IdPrefix.MERCHANT, merchantId);
    }

    @Override
    public String toString() {
        return code();
    }
}
