package com.paystream.recon.matching;

import com.paystream.events.reconciliation.DiscrepancyKind;
import com.paystream.recon.matching.Snapshot.BankRecord;
import com.paystream.recon.matching.Snapshot.OurOperation;
import com.paystream.recon.matching.Snapshot.Outcome;
import com.paystream.recon.matching.Snapshot.RefundMovement;
import com.paystream.recon.projection.Fact.OurStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * The reconciliation rules (phase-09 §2.9, §2.10). Pure: a snapshot in, findings and resolutions
 * out, so every rule is a unit test.
 *
 * <p>Every run compares <b>everything</b> ingested so far, not one day: a discrepancy a later fact
 * explains (a ledger event that was late, a corrected projection) is closed by the next run, with
 * no bookkeeping of what each run looked at. The cost grows with history (as built §14.4).
 *
 * <p>Per bank record (keyed by acquirer request id):
 *
 * <pre>
 * we have it as UNKNOWN            → RESOLVED: the bank's answer is the outcome (once)
 * bank succeeded, we have nothing,
 *   or a non-success               → MISSING_AT_US (an authorization we declined: also RESOLVED
 *                                    SUCCEEDED, so payment-service voids the payer's hold)
 * bank declined, we say succeeded  → MISSING_AT_BANK
 * both succeeded, amounts differ   → AMOUNT_MISMATCH
 * a capture or refund both agree on (or resolved SUCCEEDED by an earlier run):
 *   payment-service has no money movement → MISSING_AT_US
 *   the books have no entry               → MISSING_IN_LEDGER
 *   any amount differs from the bank's    → AMOUNT_MISMATCH
 * </pre>
 *
 * Per operation of ours with no bank record, judged only once the files for its day D and D+1 are
 * both in (P9-8; before that it is "awaiting"):
 *
 * <pre>
 * SUCCEEDED → MISSING_AT_BANK
 * UNKNOWN   → RESOLVED NOT_PROCESSED
 * </pre>
 *
 * The money checks of an operation resolved in <b>this</b> run wait for the next run: the
 * resolution reaches payment-service first (9d), then money moves.
 */
public final class Matcher {

    private Matcher() {}

    public static MatchResult match(Snapshot s) {
        Map<String, Finding> findings = new LinkedHashMap<>();
        List<Resolution> resolutions = new ArrayList<>();
        int matched = 0;
        int awaiting = 0;

        for (BankRecord b : new TreeMap<>(s.bank()).values()) {
            int before = findings.size();
            int resolvedBefore = resolutions.size();
            OurOperation o = s.ours().get(b.requestId());
            if (o != null && o.status() == OurStatus.UNKNOWN) {
                Outcome earlier = s.resolved().get(b.requestId());
                if (earlier == null) {
                    resolutions.add(
                            new Resolution(
                                    b.requestId(),
                                    b.paymentId(),
                                    b.operation(),
                                    b.succeeded() ? Outcome.SUCCEEDED : Outcome.DECLINED,
                                    b.amount(),
                                    b.businessDate()));
                } else if (earlier == Outcome.SUCCEEDED) {
                    money(s, b, findings);
                }
            } else if (b.succeeded()) {
                if (o == null || o.status() != OurStatus.SUCCEEDED) {
                    add(findings, DiscrepancyKind.MISSING_AT_US, b, null, ourAmount(o));
                    if (o != null
                            && "authorize".equals(b.operation())
                            && !s.resolved().containsKey(b.requestId())) {
                        // F9-j: we told the merchant "no", the payer has a hold: payment-service
                        // voids it on this resolution (its late-success path, F7-m)
                        resolutions.add(
                                new Resolution(
                                        b.requestId(),
                                        b.paymentId(),
                                        b.operation(),
                                        Outcome.SUCCEEDED,
                                        b.amount(),
                                        b.businessDate()));
                    }
                } else {
                    if (differs(b.amount(), o.amount())) {
                        add(findings, DiscrepancyKind.AMOUNT_MISMATCH, b, null, o.amount());
                    }
                    money(s, b, findings);
                }
            } else if (o != null && o.status() == OurStatus.SUCCEEDED) {
                add(findings, DiscrepancyKind.MISSING_AT_BANK, b, null, o.amount());
            }
            if (findings.size() == before && resolutions.size() == resolvedBefore) {
                matched++;
            }
        }

        for (OurOperation o : new TreeMap<>(s.ours()).values()) {
            if (s.bank().containsKey(o.requestId())
                    || o.status() == OurStatus.DECLINED
                    || o.status() == OurStatus.FAILED
                    || o.businessDate().isBefore(s.firstFile())) {
                continue;
            }
            if (s.lastFile().isBefore(o.businessDate().plusDays(1))) {
                awaiting++; // the file for D or D+1 isn't in yet: absent proves nothing
            } else if (o.status() == OurStatus.SUCCEEDED) {
                Finding f =
                        new Finding(
                                DiscrepancyKind.MISSING_AT_BANK,
                                o.requestId(),
                                o.paymentId(),
                                refundOf(s, o.requestId()),
                                o.businessDate(),
                                null,
                                o.amount());
                findings.putIfAbsent(key(f), f);
            } else if (!s.resolved().containsKey(o.requestId())) {
                resolutions.add(
                        new Resolution(
                                o.requestId(),
                                o.paymentId(),
                                o.operation(),
                                Outcome.NOT_PROCESSED,
                                null,
                                o.businessDate()));
            }
        }
        return new MatchResult(List.copyOf(findings.values()), resolutions, matched, awaiting);
    }

    /** A capture or refund the bank did: did payment-service move the money, did the books? */
    private static void money(Snapshot s, BankRecord b, Map<String, Finding> findings) {
        switch (b.operation()) {
            case "capture" -> {
                Long moved = s.captures().get(b.paymentId());
                if (moved == null) {
                    add(findings, DiscrepancyKind.MISSING_AT_US, b, null, null);
                    return;
                }
                if (differs(b.amount(), moved)) {
                    add(findings, DiscrepancyKind.AMOUNT_MISMATCH, b, null, moved);
                }
                books(findings, b, null, moved, s.capturePostings().get(b.paymentId()));
            }
            case "refund" -> {
                RefundMovement moved = s.refunds().get(b.requestId());
                if (moved == null) {
                    add(findings, DiscrepancyKind.MISSING_AT_US, b, null, null);
                    return;
                }
                if (differs(b.amount(), moved.amount())) {
                    add(
                            findings,
                            DiscrepancyKind.AMOUNT_MISMATCH,
                            b,
                            moved.refundId(),
                            moved.amount());
                }
                books(
                        findings,
                        b,
                        moved.refundId(),
                        moved.amount(),
                        s.refundPostings().get(moved.refundId()));
            }
            default -> {} // authorize, void: no money moves
        }
    }

    private static void books(
            Map<String, Finding> findings, BankRecord b, UUID refund, long moved, Long booked) {
        if (booked == null) {
            add(findings, DiscrepancyKind.MISSING_IN_LEDGER, b, refund, moved);
        } else if (differs(b.amount(), booked)) {
            add(findings, DiscrepancyKind.AMOUNT_MISMATCH, b, refund, booked);
        }
    }

    private static void add(
            Map<String, Finding> findings,
            DiscrepancyKind kind,
            BankRecord b,
            UUID refund,
            Long ourAmount) {
        Finding f =
                new Finding(
                        kind,
                        b.requestId(),
                        b.paymentId(),
                        refund,
                        b.businessDate(),
                        b.amount(),
                        ourAmount);
        findings.putIfAbsent(key(f), f); // the first difference of a kind is the one reported
    }

    private static UUID refundOf(Snapshot s, String requestId) {
        RefundMovement r = s.refunds().get(requestId);
        return r == null ? null : r.refundId();
    }

    private static Long ourAmount(OurOperation o) {
        return o == null ? null : o.amount();
    }

    private static boolean differs(Long bank, Long ours) {
        return bank != null && ours != null && !Objects.equals(bank, ours);
    }

    private static String key(Finding f) {
        return f.kind() + "|" + f.requestId();
    }
}
