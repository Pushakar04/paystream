package com.paystream.common.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublicIdsTest {

    @Test
    void roundTripsRandomUuidsIncludingExtremes() {
        List<UUID> samples = new ArrayList<>();
        samples.add(new UUID(0L, 0L));
        samples.add(new UUID(-1L, -1L)); // all 128 bits set
        samples.add(new UUID(Long.MIN_VALUE, 1L));
        for (int i = 0; i < 10_000; i++) {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            samples.add(new UUID(r.nextLong(), r.nextLong()));
        }

        for (UUID uuid : samples) {
            String id = PublicIds.encode(IdPrefix.PAYMENT, uuid);
            assertThat(id).startsWith("pay_").hasSize(4 + 26);
            assertThat(PublicIds.decode(IdPrefix.PAYMENT, id)).isEqualTo(uuid);
        }
    }

    @Test
    void knownVectorsMatchCrockfordBase32() {
        assertThat(PublicIds.encodeBase32(new UUID(0L, 0L)))
                .isEqualTo("00000000000000000000000000");
        assertThat(PublicIds.encodeBase32(new UUID(-1L, -1L)))
                .isEqualTo("7ZZZZZZZZZZZZZZZZZZZZZZZZZ");
        assertThat(PublicIds.encodeBase32(new UUID(0L, 31L)))
                .isEqualTo("0000000000000000000000000Z");
    }

    @Test
    void encodedIdsSortInGenerationOrder() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            ids.add(PublicIds.newId(IdPrefix.EVENT));
        }
        assertThat(ids).isSorted();
    }

    @Test
    void generatedUuidsAreVersion7() {
        UUID uuid = UuidV7.next();
        assertThat(uuid.version()).isEqualTo(7);
        assertThat(uuid.variant()).isEqualTo(2); // RFC 9562 variant
    }

    @Test
    void decodeIsCaseInsensitive() {
        UUID uuid = UuidV7.next();
        String id = PublicIds.encode(IdPrefix.REFUND, uuid);
        String lower = "re_" + id.substring(3).toLowerCase();
        assertThat(PublicIds.decode(IdPrefix.REFUND, lower)).isEqualTo(uuid);
    }

    @Test
    void rejectsWrongPrefix() {
        String refundId = PublicIds.newId(IdPrefix.REFUND);
        assertThatThrownBy(() -> PublicIds.decode(IdPrefix.PAYMENT, refundId))
                .isInstanceOf(InvalidPublicIdException.class)
                .hasMessageContaining("pay_");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "pay_",
                "pay_0000000000000000000000000", // 25 chars
                "pay_000000000000000000000000000", // 27 chars
                "pay_0000000000000000000000000U", // U is not in the alphabet
                "pay_000000000000000000000000-0",
                "pay_80000000000000000000000000", // first char > 7 overflows 128 bits
                "pay_0000000000000000000000000é"
            })
    void rejectsMalformedIds(String input) {
        assertThatThrownBy(() -> PublicIds.decode(IdPrefix.PAYMENT, input))
                .isInstanceOf(InvalidPublicIdException.class);
    }

    @Test
    void rejectsNull() {
        assertThatThrownBy(() -> PublicIds.decode(IdPrefix.PAYMENT, null))
                .isInstanceOf(InvalidPublicIdException.class);
    }
}
