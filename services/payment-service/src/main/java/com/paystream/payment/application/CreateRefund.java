package com.paystream.payment.application;

import com.paystream.payment.domain.RefundReason;
import java.util.Map;

/**
 * What a merchant asks to refund, already parsed by the HTTP layer.
 *
 * @param amount null = everything still refundable
 * @param reason null = none given
 */
public record CreateRefund(Long amount, RefundReason reason, Map<String, String> metadata) {}
