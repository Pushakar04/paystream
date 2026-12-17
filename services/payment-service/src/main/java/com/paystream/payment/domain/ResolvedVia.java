package com.paystream.payment.domain;

/** How a refund's outcome became known (stored in {@code refunds.resolved_via}). */
public enum ResolvedVia {
    /** The answer to the refund request itself. */
    REQUEST,
    /** An inquiry after an unknown outcome. */
    INQUIRY,
    /** The acquirer's activity file (9d). */
    RECONCILIATION
}
