package com.paystream.recon.matching;

import com.paystream.recon.projection.Fact.OurStatus;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

/**
 * Everything a run compares, read in one transaction.
 *
 * @param firstFile the first business date ever ingested: older operations are out of scope
 * @param lastFile the newest ingested business date
 * @param bank file records by request id
 * @param ours our operations by request id
 * @param captures money payment-service captured, by payment
 * @param refunds refunds payment-service settled, by their bank request id
 * @param capturePostings capture entries in the books, by payment
 * @param refundPostings refund entries in the books, by refund
 * @param resolved resolutions recorded by earlier runs, by request id
 */
public record Snapshot(
        LocalDate firstFile,
        LocalDate lastFile,
        Map<String, BankRecord> bank,
        Map<String, OurOperation> ours,
        Map<UUID, Long> captures,
        Map<String, RefundMovement> refunds,
        Map<UUID, Long> capturePostings,
        Map<UUID, Long> refundPostings,
        Map<String, Outcome> resolved) {

    /** What the bank says it did with one request. */
    public record BankRecord(
            String requestId,
            UUID paymentId,
            String operation,
            String status,
            Long amount,
            LocalDate businessDate) {

        public boolean succeeded() {
            return !"DECLINED".equals(status);
        }
    }

    /** What we say: the reply projection. */
    public record OurOperation(
            String requestId,
            UUID paymentId,
            String operation,
            OurStatus status,
            Long amount,
            LocalDate businessDate) {}

    public record RefundMovement(UUID refundId, long amount) {}

    /** The bank's final word on an operation we had as UNKNOWN. */
    public enum Outcome {
        SUCCEEDED,
        DECLINED,
        /** In neither the file for its day nor the next: the bank never processed it. */
        NOT_PROCESSED
    }
}
