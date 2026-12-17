package com.paystream.notification.infrastructure;

import java.nio.ByteBuffer;
import java.util.UUID;

/** UUID ↔ {@code BINARY(16)} (ADR-0009: UUIDv7 stored big-endian, so ids sort by time). */
public final class Binary {

    public static byte[] bytes(UUID uuid) {
        if (uuid == null) {
            return null;
        }
        return ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits())
                .array();
    }

    public static UUID uuid(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong());
    }

    private Binary() {}
}
