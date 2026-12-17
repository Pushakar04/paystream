package com.paystream.notification.endpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.common.error.ErrorCode;
import com.paystream.common.error.PaystreamException;
import java.util.List;
import org.junit.jupiter.api.Test;

class EventTypesTest {

    @Test
    void tenPublicTypes() {
        assertThat(EventTypes.PUBLIC).hasSize(10);
    }

    @Test
    void duplicatesAreRemovedKeepingOrder() {
        assertThat(
                        EventTypes.normalize(
                                List.of("refund.failed", "payment.captured", "refund.failed")))
                .containsExactly("refund.failed", "payment.captured");
    }

    @Test
    void internalOrUnknownNamesAreRefused() {
        // internal event names (and typos) are not a public contract
        for (String type :
                List.of("payment.created", "payment.capture_requested", "Payment.Captured", "")) {
            assertThatThrownBy(() -> EventTypes.normalize(List.of(type)))
                    .isInstanceOf(PaystreamException.class)
                    .extracting(e -> ((PaystreamException) e).errorCode())
                    .isEqualTo(ErrorCode.UNKNOWN_EVENT_TYPE);
        }
    }

    @Test
    void wildcardAloneOrNotAtAll() {
        assertThat(EventTypes.normalize(List.of("*"))).containsExactly("*");
        assertThatThrownBy(() -> EventTypes.normalize(List.of("*", "payment.captured")))
                .extracting(e -> ((PaystreamException) e).errorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> EventTypes.normalize(List.of()))
                .extracting(e -> ((PaystreamException) e).errorCode())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void matching() {
        assertThat(EventTypes.matches(List.of("*"), "refund.failed")).isTrue();
        assertThat(EventTypes.matches(List.of("payment.captured"), "payment.captured")).isTrue();
        assertThat(EventTypes.matches(List.of("payment.captured"), "refund.failed")).isFalse();
    }
}
