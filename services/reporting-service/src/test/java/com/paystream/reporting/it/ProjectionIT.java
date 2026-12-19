package com.paystream.reporting.it;

import static com.paystream.reporting.infrastructure.Binary.bytes;
import static org.assertj.core.api.Assertions.assertThat;

import com.paystream.common.id.IdPrefix;
import com.paystream.common.id.PublicIds;
import com.paystream.events.EventEnvelope;
import com.paystream.events.Topics;
import com.paystream.reporting.archive.ArchivedEvent;
import com.paystream.reporting.messaging.ReportingTopics;
import com.paystream.reporting.projection.EventApplier;
import com.paystream.reporting.projection.PaymentRow;
import com.paystream.reporting.projection.Projector;
import com.paystream.reporting.projection.StatsDelta;
import com.paystream.reporting.support.AbstractReportingIT;
import com.paystream.reporting.support.TestPayment;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The consumer, the archive and both read models against real Kafka and MySQL (phase-12 §8). */
class ProjectionIT extends AbstractReportingIT {

    static final Instant T0 = Instant.parse("2026-12-01T18:29:00Z");

    @Autowired MeterRegistry meters;
    @Autowired EventApplier applier;
    @Autowired PrometheusMeterRegistry prometheus;

    static PaymentRow fold(List<EventEnvelope> events) {
        PaymentRow row = null;
        for (EventEnvelope e : events) {
            row = Projector.apply(row, e);
        }
        return row;
    }

    @Test
    void aPaymentsWholeLifeIsArchivedAndProjected() {
        TestPayment p = new TestPayment(5_000, T0);
        List<EventEnvelope> events = p.capturedWithRefunds(100, 2_000);

        publish(events);

        await("all archived", () -> archived(p.payment) == events.size());
        PaymentRow row = row(p.payment);
        assertThat(row).isEqualTo(fold(events)); // every column survives the round trip
        assertThat(row.status()).isEqualTo("PARTIALLY_REFUNDED");
        byte[] merchant = bytes(PublicIds.decode(IdPrefix.MERCHANT, p.merchant));
        assertThat(
                        sum(
                                "SELECT SUM(captured_amount) FROM merchant_stats_15m WHERE"
                                        + " merchant_id = ?",
                                merchant))
                .isEqualTo(5_000);
        assertThat(
                        sum(
                                "SELECT SUM(refunded_amount) FROM merchant_stats_15m WHERE"
                                        + " merchant_id = ?",
                                merchant))
                .isEqualTo(2_000);
        assertThat(
                        sum(
                                "SELECT SUM(fee_amount) FROM merchant_stats_15m WHERE merchant_id ="
                                        + " ?",
                                merchant))
                .isEqualTo(100);
        assertThat(count("SELECT COUNT(*) FROM merchant_stats_15m WHERE merchant_id = ?", merchant))
                .as("18:29:01 to 18:29:12: one quarter hour, 18:15")
                .isOne();
    }

    /** F12-a: an outbox that published twice, a redelivery, a replay of an applied record. */
    @Test
    void theSameEventDeliveredThreeTimesCountsOnce() {
        TestPayment p = new TestPayment(5_000, T0);
        List<EventEnvelope> events = p.capturedWithRefunds(100);
        EventEnvelope captured = events.get(4);

        publish(events);
        publish(captured, captured);
        EventEnvelope marker = p.refundCreated(TestPayment.newRefund(), 1);
        publish(marker); // same partition: once it is archived, the duplicates were handled

        await("marker archived", () -> archived(p.payment) == events.size() + 1);
        byte[] merchant = bytes(PublicIds.decode(IdPrefix.MERCHANT, p.merchant));
        assertThat(
                        count(
                                "SELECT SUM(captured_count) FROM merchant_stats_15m WHERE"
                                        + " merchant_id = ?",
                                merchant))
                .isOne();
        assertThat(row(p.payment).amountCaptured()).isEqualTo(5_000);
        assertThat(meters.counter("paystream.projection.skipped", "reason", "duplicate").count())
                .isGreaterThanOrEqualTo(2);
    }

    /** F12-b: captured parked in the DLT, a refund applied, then the capture replayed. */
    @Test
    void aCaptureReplayedAfterARefundDoesNotMoveTheStatusBack() {
        TestPayment p = new TestPayment(5_000, T0);
        List<EventEnvelope> events = p.capturedWithRefunds(100, 2_000);
        List<EventEnvelope> late = new ArrayList<>(events);
        EventEnvelope captured = late.remove(4);

        publish(late);
        await("refund applied", () -> archived(p.payment) == late.size());
        assertThat(row(p.payment).status()).isEqualTo("PARTIALLY_REFUNDED");
        publish(captured);

        await("capture applied", () -> archived(p.payment) == events.size());
        assertThat(row(p.payment)).isEqualTo(fold(events));
    }

    /** F12-c: the ledger topic is ahead of the payment topic. */
    @Test
    void aLedgerEntryBeforeThePaymentLeavesAStubThatTheEventsComplete() {
        TestPayment p = new TestPayment(5_000, T0);
        List<EventEnvelope> events = p.capturedWithRefunds(100);
        EventEnvelope ledger = events.get(5);

        publish(ledger);
        await("stub", () -> row(p.payment) != null);
        assertThat(row(p.payment).status()).isNull();
        assertThat(row(p.payment).feeAmount()).isEqualTo(100);
        publish(events.subList(0, 5));

        await("complete", () -> archived(p.payment) == events.size());
        assertThat(row(p.payment)).isEqualTo(fold(events));
    }

    /**
     * Many payments at once, their payment and ledger events interleaved across topics and consumer
     * threads: every row is what the pure projector says, and the stats are the sum of every
     * event's contribution.
     */
    @Test
    void manyPaymentsAtOnceGiveTheSameRowsAsThePureProjector() {
        String merchant = PublicIds.newId(IdPrefix.MERCHANT);
        List<List<EventEnvelope>> histories = new ArrayList<>();
        List<EventEnvelope> all = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            TestPayment p =
                    new TestPayment(merchant, 1_000 + i, "INR", false, T0.plusSeconds(37L * i));
            List<EventEnvelope> h = p.capturedWithRefunds(20, i % 3 == 0 ? 1_000 + i : 300);
            histories.add(h);
            all.addAll(h);
        }
        // ledger events on their own topic: shuffle them among the payment events
        Collections.shuffle(all, new Random(12));
        List<EventEnvelope> ordered = new ArrayList<>();
        for (List<EventEnvelope> h : histories) {
            ordered.addAll(
                    h.stream().filter(e -> e.type().topic() == Topics.PAYMENT_EVENTS).toList());
        }
        List<EventEnvelope> ledger =
                all.stream().filter(e -> e.type().topic() == Topics.LEDGER_EVENTS).toList();
        int l = 0;
        List<EventEnvelope> interleaved = new ArrayList<>();
        for (int i = 0; i < ordered.size(); i++) {
            interleaved.add(ordered.get(i));
            if (i % 4 == 0 && l < ledger.size()) {
                interleaved.add(ledger.get(l++));
            }
        }
        interleaved.addAll(ledger.subList(l, ledger.size()));

        publish(interleaved);

        await("all archived", () -> count("SELECT COUNT(*) FROM event_log") == interleaved.size());
        for (List<EventEnvelope> h : histories) {
            String payment = h.getFirst().aggregateId();
            assertThat(row(payment)).as(payment).isEqualTo(fold(h));
        }
        long expectedFees =
                interleaved.stream()
                        .map(Projector::stats)
                        .flatMap(java.util.Optional::stream)
                        .mapToLong(StatsDelta::feeAmount)
                        .sum();
        long expectedCaptured =
                interleaved.stream()
                        .map(Projector::stats)
                        .flatMap(java.util.Optional::stream)
                        .mapToLong(StatsDelta::capturedAmount)
                        .sum();
        byte[] m = bytes(PublicIds.decode(IdPrefix.MERCHANT, merchant));
        assertThat(sum("SELECT SUM(fee_amount) FROM merchant_stats_15m WHERE merchant_id = ?", m))
                .isEqualTo(expectedFees)
                .isEqualTo(40 * 20);
        assertThat(
                        sum(
                                "SELECT SUM(captured_amount) FROM merchant_stats_15m WHERE"
                                        + " merchant_id = ?",
                                m))
                .isEqualTo(expectedCaptured);
        assertThat(
                        count(
                                "SELECT COUNT(*) FROM merchant_stats_15m WHERE merchant_id = ?"
                                        + " AND (MINUTE(bucket_start) % 15 <> 0"
                                        + " OR SECOND(bucket_start) <> 0)",
                                m))
                .isZero();
    }

    /**
     * The row lock: many transactions apply to one payment at the same moment (a payment event and
     * a ledger event on two consumer threads, here 40 ledger entries on 8 threads). Without {@code
     * FOR UPDATE} two of them read the same row, both add their fee and one write is lost.
     */
    @Test
    void concurrentEventsForOnePaymentLoseNoUpdate() throws Exception {
        TestPayment p = new TestPayment(5_000, T0);
        List<EventEnvelope> setup = p.capturedWithRefunds(0);
        List<EventEnvelope> entries = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            entries.add(p.ledgerCapture(3));
        }
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            applyDirectly(setup.getFirst()); // the row exists: every thread updates it
            java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<Boolean>> results = new ArrayList<>();
            for (EventEnvelope e : entries) {
                results.add(
                        pool.submit(() -> {
                            start.await();
                            return applyWithRetry(e);
                        }));
            }
            start.countDown();
            for (java.util.concurrent.Future<Boolean> r : results) {
                assertThat(r.get()).isTrue();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(row(p.payment).feeAmount()).isEqualTo(40 * 3);
        assertThat(row(p.payment).netAmount()).isEqualTo(40L * (5_000 - 3));
    }

    private boolean applyDirectly(EventEnvelope e) {
        return applier.apply(
                new ArchivedEvent(
                        PublicIds.decode(IdPrefix.EVENT, e.eventId()),
                        e.type().topic().name(),
                        0,
                        0,
                        e.eventType(),
                        e.eventVersion(),
                        Projector.paymentId(e),
                        Projector.merchantId(e),
                        e.occurredAt(),
                        Instant.now(),
                        CODEC.encode(e)),
                e);
    }

    /** As the consumer's error handler does: a deadlock between the threads is tried again. */
    private boolean applyWithRetry(EventEnvelope e) throws InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return applyDirectly(e);
            } catch (org.springframework.dao.TransientDataAccessException
                    | org.springframework.dao.RecoverableDataAccessException retry) {
                if (attempt > 20) {
                    throw retry;
                }
                Thread.sleep(10);
            }
        }
    }

    /** A newer producer's version of a consumed type, or a broken message, is parked, not lost. */
    @Test
    void anUnknownVersionAndAMalformedMessageGoToTheDeadLetterTopic() {
        TestPayment p = new TestPayment(5_000, T0);
        EventEnvelope created = p.created(com.paystream.events.payment.CaptureMethod.AUTOMATIC);
        String json = new String(CODEC.encode(created), StandardCharsets.UTF_8);
        String v9 = json.replace("\"event_version\":1", "\"event_version\":9");
        assertThat(v9).isNotEqualTo(json);
        double parked =
                meters.counter("paystream.consumer.dlt", "group", ReportingTopics.GROUP).count();

        publishRaw(Topics.PAYMENT_EVENTS, p.payment, v9.getBytes(StandardCharsets.UTF_8));
        publishRaw(Topics.PAYMENT_EVENTS, p.payment, "not json".getBytes(StandardCharsets.UTF_8));

        String dlt = ReportingTopics.dlt(Topics.PAYMENT_EVENTS).name();
        awaitRecord(
                dlt,
                Topics.PAYMENT_EVENTS.partitions(),
                r -> new String(r.value(), StandardCharsets.UTF_8).contains("\"event_version\":9"));
        awaitRecord(
                dlt,
                Topics.PAYMENT_EVENTS.partitions(),
                r -> new String(r.value(), StandardCharsets.UTF_8).equals("not json"));
        await(
                "both counted",
                () ->
                        meters.counter("paystream.consumer.dlt", "group", ReportingTopics.GROUP)
                                        .count()
                                >= parked + 2);
        assertThat(archived(p.payment)).isZero();
        assertThat(row(p.payment)).isNull();
    }

    /** F12-l: the lag metrics are on the scrape page (exit criterion, with 12c). */
    @Test
    void lagIsExposedInRecordsAndInSeconds() {
        TestPayment p = new TestPayment(5_000, Instant.now().minusSeconds(30));
        publish(p.created(com.paystream.events.payment.CaptureMethod.AUTOMATIC));
        await("applied", () -> archived(p.payment) == 1);

        await(
                "Kafka's records lag is bound",
                () -> prometheus.scrape().contains("kafka_consumer_fetch_manager_records_lag_max"));
        String page = prometheus.scrape();
        assertThat(page)
                .contains("paystream_projection_event_age_seconds_bucket")
                .contains("paystream_projection_event_age_seconds_count")
                .contains("paystream_projection_last_applied_timestamp_seconds")
                .contains("paystream_projection_applied_total{");
        double last = meters.get("paystream.projection.last.applied.timestamp").gauge().value();
        assertThat(last).isGreaterThan(Instant.now().minusSeconds(60).getEpochSecond());
        assertThat(
                        meters.get("paystream.projection.event.age")
                                .timer()
                                .max(java.util.concurrent.TimeUnit.SECONDS))
                .as("this event was about 30 s old when applied")
                .isGreaterThanOrEqualTo(29);
    }
}
