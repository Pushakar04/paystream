package com.paystream.payment.domain;

import java.util.Objects;
import java.util.UUID;

/** Who caused a status change: an API key, a dashboard user, or Paystream itself (SYSTEM). */
public record Actor(Type type, UUID id) {

    public enum Type {
        API_KEY,
        USER,
        SYSTEM
    }

    private static final Actor SYSTEM = new Actor(Type.SYSTEM, null);

    public Actor {
        Objects.requireNonNull(type, "type");
        if ((type == Type.SYSTEM) != (id == null)) {
            throw new IllegalArgumentException("SYSTEM has no id; every other actor has one");
        }
    }

    public static Actor apiKey(UUID keyId) {
        return new Actor(Type.API_KEY, keyId);
    }

    public static Actor user(UUID userId) {
        return new Actor(Type.USER, userId);
    }

    public static Actor system() {
        return SYSTEM;
    }
}
