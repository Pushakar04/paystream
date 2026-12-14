package com.paystream.payment.domain;

/** AUTOMATIC: capture right after authorization. MANUAL: the merchant captures later (Phase 6). */
public enum CaptureMethod {
    AUTOMATIC,
    MANUAL
}
