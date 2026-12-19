package com.paystream.reporting.api;

import com.paystream.reporting.api.Dtos.SummaryResponse;
import com.paystream.reporting.query.SummaryReport;
import com.paystream.security.Caller;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /v1/reports/summary}: HTTP only; the rules are in {@link SummaryReport}. */
@RestController
public class ReportController {

    private final SummaryReport reports;

    public ReportController(SummaryReport reports) {
        this.reports = reports;
    }

    @GetMapping("/v1/reports/summary")
    public SummaryResponse summary(
            @AuthenticationPrincipal Caller caller,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String granularity,
            @RequestParam(required = false) String timezone,
            @RequestParam(required = false) String livemode) {
        return SummaryResponse.of(
                reports.summary(
                        caller,
                        new SummaryReport.Request(
                                from,
                                to,
                                granularity,
                                timezone,
                                Params.bool("livemode", livemode))));
    }
}
