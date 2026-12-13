package com.paystream.common.id;

import com.fasterxml.uuid.Generators;
import com.fasterxml.uuid.impl.TimeBasedEpochGenerator;
import java.util.UUID;

/**
 * Generates UUID version 7 identifiers (RFC 9562).
 *
 * <p>Layout: 48-bit Unix timestamp in milliseconds, then version/variant bits, then random bits.
 * Because the most significant bits are time, new IDs sort after older ones. In MySQL/InnoDB the
 * primary key IS the clustered index, so time-ordered keys append to the right-hand side of the
 * B+tree (like AUTO_INCREMENT) instead of splitting random pages (like UUIDv4). Unlike
 * AUTO_INCREMENT they are globally unique without a central counter, so data can later be sharded
 * or merged without re-keying. See ADR-0009.
 *
 * <p>We use the battle-tested java-uuid-generator library rather than hand-rolling bit twiddling:
 * its generator is thread-safe and monotonic within the same millisecond.
 */
public final class UuidV7 {

    private static final TimeBasedEpochGenerator GENERATOR = Generators.timeBasedEpochGenerator();

    private UuidV7() {}

    public static UUID next() {
        return GENERATOR.generate();
    }
}
