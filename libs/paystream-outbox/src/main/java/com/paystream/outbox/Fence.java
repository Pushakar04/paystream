package com.paystream.outbox;

/**
 * Proof of leadership: the lease owner and the fencing token it got when it took the lease.
 *
 * <p>Every write the relay makes after sending (mark published, record failure) is accepted only if
 * the lease row still has this owner and token. A leader that was paused past its lease (GC,
 * stopped VM) and wakes up finds a newer token and its writes change nothing (design §2.5).
 */
public record Fence(String owner, long token) {}
