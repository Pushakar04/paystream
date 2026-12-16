package com.paystream.ledger.domain;

/**
 * Paystream's fee: one platform rate in basis points (1 bps = 0.01%) (P8-6, design §2.5).
 *
 * <p>{@code fee = round_half_up(amount × bps / 10,000)}, in minor units. Computed without the
 * intermediate product {@code amount × bps}, so no amount can overflow it:
 *
 * <pre>
 * amount = q × 10,000 + r          (0 ≤ r < 10,000)
 * fee    = q × bps + round_half_up(r × bps / 10,000)
 * </pre>
 *
 * The first term is exact because {@code q × 10,000 × bps / 10,000 = q × bps}; only the remainder
 * needs rounding. {@code q × bps ≤ amount} because {@code bps ≤ 10,000}.
 */
public record FeeSchedule(int rateBps) {

    public static final int MAX_BPS = 10_000;

    public FeeSchedule {
        if (rateBps < 0 || rateBps > MAX_BPS) {
            throw new IllegalArgumentException(
                    "fee rate must be 0-" + MAX_BPS + " bps (0-100%), was " + rateBps);
        }
    }

    public long feeOn(long amount) {
        if (amount < 0) {
            throw new IllegalArgumentException("amount must be >= 0, was " + amount);
        }
        long q = amount / MAX_BPS;
        long r = amount % MAX_BPS;
        return q * rateBps + (r * rateBps + MAX_BPS / 2) / MAX_BPS;
    }
}
