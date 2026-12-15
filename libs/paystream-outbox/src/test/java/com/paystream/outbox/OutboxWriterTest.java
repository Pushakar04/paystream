package com.paystream.outbox;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.paystream.events.EventCodec;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.IllegalTransactionStateException;

class OutboxWriterTest {

    @Test
    void writingOutsideATransactionIsRefused() {
        OutboxRepository repository = mock(OutboxRepository.class);
        OutboxWriter writer = new OutboxWriter(repository, new EventCodec());

        assertThatThrownBy(() -> writer.append(TestEvents.paymentCreated("pay_x", 1)))
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("business transaction");
        verify(repository, never()).insert(any());
    }
}
