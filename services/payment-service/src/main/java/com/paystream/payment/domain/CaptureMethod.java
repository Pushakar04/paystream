package com.paystream.payment.domain;

/** AUTOMATIC: capture right after authorization. MANUAL: the merchant captures later (Phase 7). */
public enum CaptureMethod {
    AUTOMATIC,
    MANUAL
}
