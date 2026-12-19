package com.paystream.reporting.query;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.InvalidPublicIdException;
import com.paystream.common.id.PublicIds;
import com.paystream.events.payment.PaymentStatus;
import com.paystream.reporting.ReportingProperties;
import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.query.PaymentListStore.Criteria;
import com.paystream.reporting.query.PaymentListStore.Cursor;
import com.paystream.security.Caller;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * {@code GET /v1/payments} (phase-12 §5.1): the merchant's payments, newest first, from the read
 * model. Eventually consistent (§2.8): a payment appears once its events have been projected, so
 * the list can be a moment behind {@code GET /v1/payments/{id}} on payment-service.
 *
 * <p>Paging follows the API's existing convention (the delivery and audit logs): {@code
 * starting_after=<pay_ id>} plus {@code has_more}. The id is the last payment of the previous page;
 * it must be one this caller can list, else 400. Because the boundary is that row's position in the
 * sort, not a count, payments created while paging never shift a page (F12-f).
 */
@Service
public class PaymentHistory {

    public static final int DEFAULT_LIMIT = 20;
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    /** Raw query parameters, as received. */
    public record Request(
            String status,
            String currency,
            String createdGte,
            String createdLt,
            String startingAfter,
            Integer limit,
            Boolean livemode) {}

    public record Page(boolean livemode, List<PaymentRow> data, boolean hasMore) {}

    private final PaymentListStore store;
    private final int maxLimit;

    public PaymentHistory(PaymentListStore store, ReportingProperties properties) {
        this.store = store;
        this.maxLimit = properties.list().maxLimit();
    }

    public Page list(Caller caller, Request request) {
        boolean livemode = ReadAccess.livemode(caller, request.livemode());
        int limit = limit(request.limit());
        Instant gte = instant("created_gte", request.createdGte());
        Instant lt = instant("created_lt", request.createdLt());
        if (gte != null && lt != null && !gte.isBefore(lt)) {
            throw invalid("created_gte must be before created_lt.");
        }
        UUID merchant = caller.merchantId();
        Cursor after = cursor(merchant, livemode, request.startingAfter());
        List<PaymentRow> rows =
                store.list(
                        new Criteria(
                                merchant,
                                livemode,
                                status(request.status()),
                                currency(request.currency()),
                                gte,
                                lt,
                                after,
                                limit + 1)); // one more than asked: is there a next page?
        boolean hasMore = rows.size() > limit;
        return new Page(livemode, hasMore ? rows.subList(0, limit) : rows, hasMore);
    }

    private int limit(Integer requested) {
        if (requested == null) {
            return DEFAULT_LIMIT;
        }
        if (requested < 1 || requested > maxLimit) {
            throw invalid("limit must be between 1 and " + maxLimit + ".");
        }
        return requested;
    }

    private static String status(String status) {
        if (status == null) {
            return null;
        }
        try {
            PaymentStatus s = PaymentStatus.valueOf(status);
            if (s != PaymentStatus.UNKNOWN) {
                return s.name();
            }
        } catch (IllegalArgumentException e) {
            // falls through to the error below
        }
        throw invalid("status must be a payment status, e.g. CAPTURED.");
    }

    private static String currency(String currency) {
        if (currency == null) {
            return null;
        }
        if (!CURRENCY.matcher(currency).matches()) {
            throw invalid("currency must be a 3-letter ISO code in upper case, e.g. INR.");
        }
        return currency;
    }

    private static Instant instant(String name, String value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw invalid(name + " must be an ISO-8601 instant, e.g. 2026-12-01T00:00:00Z.");
        }
    }

    private Cursor cursor(UUID merchant, boolean livemode, String startingAfter) {
        if (startingAfter == null) {
            return null;
        }
        UUID id;
        try {
            id = PublicIds.decode(IdPrefix.PAYMENT, startingAfter);
        } catch (InvalidPublicIdException e) {
            throw invalid("starting_after must be a pay_ id.");
        }
        // Another merchant's or mode's payment is the same as none: no existence leak.
        return store.cursorOf(merchant, livemode, id)
                .orElseThrow(
                        () -> invalid("starting_after must be a payment from an earlier page."));
    }

    private static PaystreamException invalid(String message) {
        return new PaystreamException(ErrorCode.VALIDATION_FAILED, message);
    }
}
