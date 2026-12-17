package com.paystream.recon.matching;

import com.paystream.recon.matching.Snapshot.Outcome;
import java.time.LocalDate;
import java.util.UUID;

/** The bank's final answer for an operation we still have as UNKNOWN (§2.9 RESOLVED). */
public record Resolution(
        String requestId,
        UUID paymentId,
        String operation,
        Outcome outcome,
        Long amount,
        LocalDate businessDate) {}
