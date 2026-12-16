package com.paystream.ledger.domain;

/**
 * The chart of accounts (Phase 8 design §2.2). Later phases add kinds (bank cash, refunds payable)
 * without changing these.
 *
 * <p>The <b>normal balance</b> is the side that makes the account grow: an asset grows with debits,
 * a liability or revenue with credits. A balance is always reported in that direction, so "we owe
 * Acme ₹1,225" is a positive 122500 on a credit-normal account.
 */
public enum AccountType {
    /** Asset: the acquirer owes us this, captured but not yet settled. */
    ACQUIRER_RECEIVABLE("acquirer_receivable", Direction.DEBIT, OwnerType.PLATFORM),
    /** Liability: Paystream owes this merchant. */
    MERCHANT_PAYABLE("merchant_payable", Direction.CREDIT, OwnerType.MERCHANT),
    /** Revenue: Paystream's fees. */
    FEE_REVENUE("fee_revenue", Direction.CREDIT, OwnerType.PLATFORM);

    private final String code;
    private final Direction normalBalance;
    private final OwnerType ownerType;

    AccountType(String code, Direction normalBalance, OwnerType ownerType) {
        this.code = code;
        this.normalBalance = normalBalance;
        this.ownerType = ownerType;
    }

    /** The first part of an account's code, e.g. {@code merchant_payable}. */
    public String code() {
        return code;
    }

    public Direction normalBalance() {
        return normalBalance;
    }

    public OwnerType ownerType() {
        return ownerType;
    }

    /**
     * Whether postings keep a running balance row for accounts of this type (P8-9). Platform
     * accounts are touched by every payment: one balance row for them would make every posting in
     * the platform queue on one row lock (the hot-account problem, design §2.9). Their balances are
     * computed from the lines instead.
     */
    public boolean keepsRunningBalance() {
        return ownerType == OwnerType.MERCHANT;
    }

    /**
     * How a line changes an account's balance, in the account's normal direction: +amount on the
     * normal side, -amount on the other.
     */
    public long signed(Direction direction, long amount) {
        return direction == normalBalance ? amount : -amount;
    }
}
