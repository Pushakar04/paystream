package com.paystream.payment.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.payment.support.AbstractPaymentIT;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Design §4: the outbox-age check reads the relay's index, not the table. */
class LoadShedderIT extends AbstractPaymentIT {

    @Test
    void theAgeQueryUsesThePendingIndexWithoutSorting() {
        Map<String, Object> plan =
                jdbc.queryForList("EXPLAIN " + LoadShedder.OLDEST_PENDING_AGE_MICROS).get(0);

        assertThat(plan.get("key")).isEqualTo("idx_outbox_pending");
        assertThat(String.valueOf(plan.get("Extra"))).doesNotContain("filesort");
    }
}
