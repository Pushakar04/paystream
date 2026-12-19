package com.paystream.reporting.api;

import com.paystream.reporting.api.Dtos.PageResponse;
import com.paystream.reporting.api.Dtos.PaymentSummary;
import com.paystream.reporting.query.PaymentHistory;
import com.paystream.reporting.query.PaymentHistory.Page;
import com.paystream.security.Caller;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /v1/payments}, the collection (P12-6: the gateway sends the list here and one payment
 * to payment-service). HTTP only; the rules are in {@link PaymentHistory}.
 */
@RestController
public class PaymentListController {

    private final PaymentHistory history;

    public PaymentListController(PaymentHistory history) {
        this.history = history;
    }

    @GetMapping("/v1/payments")
    public PageResponse<PaymentSummary> list(
            @AuthenticationPrincipal Caller caller,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String currency,
            @RequestParam(name = "created_gte", required = false) String createdGte,
            @RequestParam(name = "created_lt", required = false) String createdLt,
            @RequestParam(name = "starting_after", required = false) String startingAfter,
            @RequestParam(required = false) String limit,
            @RequestParam(required = false) String livemode) {
        Page page =
                history.list(
                        caller,
                        new PaymentHistory.Request(
                                status,
                                currency,
                                createdGte,
                                createdLt,
                                startingAfter,
                                Params.integer("limit", limit),
                                Params.bool("livemode", livemode)));
        return PageResponse.of(
                page.data().stream().map(PaymentSummary::of).toList(), page.hasMore());
    }
}
