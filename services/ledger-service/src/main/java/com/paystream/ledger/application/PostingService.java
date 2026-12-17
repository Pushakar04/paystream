package com.paystream.ledger.application;

import com.paystream.ledger.domain.AccountKey;
import com.paystream.ledger.domain.JournalEntry;
import com.paystream.ledger.infrastructure.AccountStore;
import com.paystream.ledger.infrastructure.JournalStore;
import com.paystream.ledger.infrastructure.JournalStore.Booked;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Books one journal entry: all of it or nothing (design §6.1). The order inside the transaction is
 * deliberate:
 *
 * <ol>
 *   <li>the <b>header</b> first: its unique idempotency key turns a duplicate into a no-op before
 *       anything else is touched (or locked);
 *   <li>the <b>accounts</b>, opened if needed, in code order, so two postings that open the same
 *       accounts take their key locks in the same order;
 *   <li>the <b>lines</b>;
 *   <li>the <b>running balances</b>, in account-id order (one per entry: a capture or a refund
 *       moves only the merchant's; settlements will move two, blueprint §8.1 lock order).
 * </ol>
 *
 * <p>{@code REQUIRED}: called from {@link PaymentBooking} it joins the transaction that also holds
 * the inbox row and the outbox event; called alone (tests) it is its own transaction.
 */
@Service
public class PostingService {

    private final AccountStore accounts;
    private final JournalStore journal;
    private final Clock clock;
    private final MeterRegistry meters;

    public PostingService(
            AccountStore accounts, JournalStore journal, Clock clock, MeterRegistry meters) {
        this.accounts = accounts;
        this.journal = journal;
        this.clock = clock;
        this.meters = meters;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public PostingResult post(JournalEntry entry) {
        Instant now = clock.instant();
        if (!journal.insertHeader(entry, now)) {
            Booked booked =
                    journal.existing(entry.idempotencyKey())
                            .orElseThrow(() -> new IllegalStateException("duplicate vanished"));
            if (!booked.equals(
                    new Booked(
                            entry.currency(),
                            entry.livemode(),
                            entry.merchantId(),
                            entry.total()))) {
                throw new ConflictingFactException(
                        entry.idempotencyKey()
                                + " is booked as "
                                + booked
                                + ", now posted as "
                                + entry.total()
                                + " "
                                + entry.currency()
                                + " for "
                                + entry.merchantId());
            }
            meters.counter("paystream.ledger.entries.duplicate", "reason", "idempotency_key")
                    .increment();
            return PostingResult.DUPLICATE;
        }

        Map<AccountKey, UUID> ids = new LinkedHashMap<>();
        entry.lines().stream()
                .map(l -> l.account())
                .distinct()
                .sorted(Comparator.comparing(AccountKey::code))
                .forEach(key -> ids.put(key, accounts.idFor(key, now)));

        journal.insertLines(entry, ids, now);

        entry.runningBalanceChanges().entrySet().stream()
                .sorted(Comparator.comparing(c -> ids.get(c.getKey())))
                .forEach(c -> journal.moveBalance(ids.get(c.getKey()), c.getValue(), now));

        meters.counter("paystream.ledger.entries.posted", "entry_type", entry.type().name())
                .increment();
        return PostingResult.POSTED;
    }
}
