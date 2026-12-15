package com.paystream.outbox;

import java.util.concurrent.CompletableFuture;

/** Sends one row to the broker. The future completes when the broker acknowledged it. */
@FunctionalInterface
public interface OutboxSender {

    /**
     * @throws RuntimeException if the record could not even be queued (e.g. no metadata within
     *     {@code max.block.ms}); the relay treats that like a failed future
     */
    CompletableFuture<?> send(OutboxRow row);
}
