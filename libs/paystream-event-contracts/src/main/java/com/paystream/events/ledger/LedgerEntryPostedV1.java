package com.paystream.events.ledger;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.paystream.common.id.IdPrefix;
import com.paystream.events.EventPayload;
import com.paystream.events.EventType;
import com.paystream.events.Fields;
import java.time.Instant;
import java.util.List;

/**
 * {@code ledger.entry_posted} v1: the ledger booked a movement of money (Phase 8 §5.3).
 *
 * <p>The aggregate is the <b>payment</b> the entry is about, not the entry: the released envelope
 * knows only payment, merchant and api_key aggregates, and keying by payment keeps a payment's
 * entries ordered. {@code aggregate_version} is the version of the payment event that was booked
 * (e.g. the {@code payment.captured} at version 4 → an entry at version 4).
 *
 * <p>The lines are the full entry. {@code amount}, {@code fee} and {@code net} summarize it for
 * reconciliation (Phase 9): {@code amount} = Σ debits = Σ credits, {@code net + fee = amount}.
 *
 * <p>Schema: {@code paystream-events/schemas/ledger.entry_posted/v1/}.
 *
 * <p>Revision r2 (Phase 9b): entry type {@code PAYMENT_REFUND} and the optional {@code refund_id},
 * present exactly on refund entries (a refund has no fee: {@code fee} is 0, {@code net} = {@code
 * amount}).
 *
 * @param effectiveAt when the money moved (e.g. captured_at), not when the ledger booked it
 */
public record LedgerEntryPostedV1(
        @JsonProperty(required = true) String journalEntryId,
        @JsonProperty(required = true) LedgerEntryType entryType,
        @JsonProperty(required = true) String paymentId,
        @JsonProperty(required = true) String currency,
        @JsonProperty(required = true) long amount,
        @JsonProperty(required = true) long fee,
        @JsonProperty(required = true) long net,
        @JsonProperty(required = true) List<LedgerLine> lines,
        @JsonProperty(required = true) Instant effectiveAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) String refundId)
        implements EventPayload {

    /** An entry that is not a refund's (r1 shape). */
    public LedgerEntryPostedV1(
            String journalEntryId,
            LedgerEntryType entryType,
            String paymentId,
            String currency,
            long amount,
            long fee,
            long net,
            List<LedgerLine> lines,
            Instant effectiveAt) {
        this(
                journalEntryId,
                entryType,
                paymentId,
                currency,
                amount,
                fee,
                net,
                lines,
                effectiveAt,
                null);
    }

    public LedgerEntryPostedV1 {
        Fields.publicId(IdPrefix.JOURNAL_ENTRY, journalEntryId, "journal_entry_id");
        Fields.required(entryType, "entry_type");
        Fields.publicId(IdPrefix.PAYMENT, paymentId, "payment_id");
        Fields.currency(currency, "currency");
        Fields.positiveAmount(amount, "amount");
        if (fee < 0 || net < 0 || Math.addExact(fee, net) != amount) {
            throw new IllegalArgumentException(
                    "net + fee must equal amount, both >= 0: "
                            + net
                            + " + "
                            + fee
                            + " != "
                            + amount);
        }
        Fields.required(lines, "lines");
        lines = List.copyOf(lines);
        if (lines.size() < 2) {
            throw new IllegalArgumentException(
                    "lines: an entry has at least 2, had " + lines.size());
        }
        long debits = 0;
        long credits = 0;
        for (LedgerLine line : lines) {
            if (!line.account().contains(":" + currency + ":")) {
                throw new IllegalArgumentException(
                        "lines: " + line.account() + " is not in " + currency);
            }
            if (line.direction() == LedgerDirection.DEBIT) {
                debits = Math.addExact(debits, line.amount());
            } else {
                credits = Math.addExact(credits, line.amount());
            }
        }
        if (debits != amount || credits != amount) {
            throw new IllegalArgumentException(
                    "lines must balance at amount "
                            + amount
                            + ": debits "
                            + debits
                            + ", credits "
                            + credits);
        }
        effectiveAt = Fields.millis(effectiveAt, "effective_at");
        Fields.nullablePublicId(IdPrefix.REFUND, refundId, "refund_id");
        if ((entryType == LedgerEntryType.PAYMENT_REFUND) != (refundId != null)) {
            throw new IllegalArgumentException(
                    "refund_id is required on PAYMENT_REFUND entries and only there");
        }
    }

    @Override
    public EventType eventType() {
        return EventType.LEDGER_ENTRY_POSTED_V1;
    }

    @Override
    public String aggregateId() {
        return paymentId;
    }
}
