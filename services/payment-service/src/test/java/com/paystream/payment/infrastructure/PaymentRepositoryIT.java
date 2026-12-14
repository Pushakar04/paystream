package com.paystream.payment.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.paystream.payment.domain.Actor;
import com.paystream.payment.domain.CancellationReason;
import com.paystream.payment.domain.CaptureMethod;
import com.paystream.payment.domain.Currency;
import com.paystream.payment.domain.Money;
import com.paystream.payment.domain.Payment;
import com.paystream.payment.domain.PaymentStatus;
import com.paystream.payment.support.AbstractPaymentIT;
import jakarta.persistence.EntityManagerFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Phase 3 exit criterion 2: the schema and the mapping, on real MySQL 8.4. */
class PaymentRepositoryIT extends AbstractPaymentIT {

    @Autowired PaymentRepository payments;
    @Autowired TransactionTemplate tx;
    @Autowired Clock clock;
    @Autowired PlatformTransactionManager txManager;
    @Autowired EntityManagerFactory emf;

    @Test
    void everyColumnRoundTrips() {
        Payment p = newPayment(UUID.randomUUID());
        tx.executeWithoutResult(s -> payments.save(p));

        Payment loaded = tx.execute(s -> payments.findById(p.getId()).orElseThrow());
        assertThat(loaded.getMerchantId()).isEqualTo(p.getMerchantId());
        assertThat(loaded.amount()).isEqualTo(Money.of(4999, Currency.USD));
        assertThat(loaded.getCaptureMethod()).isEqualTo(CaptureMethod.MANUAL);
        assertThat(loaded.getStatus()).isEqualTo(PaymentStatus.CREATED);
        assertThat(loaded.getCreatedAt()).isEqualTo(p.getCreatedAt()); // microseconds survive
        assertThat(loaded.getExpiresAt()).isEqualTo(p.getExpiresAt());
        assertThat(loaded.getMetadataJson()).contains("\"channel\"");
        assertThat(loaded.getVersion()).isZero();
        assertThat(loaded.isLivemode()).isTrue();
    }

    @Test
    void aStatusChangeBumpsTheVersionAndAppendsHistory() {
        Payment p = newPayment(UUID.randomUUID());
        tx.executeWithoutResult(s -> payments.save(p));
        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        long collectionLoadsBefore = stats.getCollectionLoadCount();
        tx.executeWithoutResult(s ->
                payments.findById(p.getId())
                        .orElseThrow()
                        .cancel(
                                CancellationReason.ABANDONED,
                                Actor.apiKey(UUID.randomUUID()),
                                clock.instant()));

        // Appending to the history bag queued an INSERT without loading the existing rows:
        assertThat(stats.getCollectionLoadCount()).isEqualTo(collectionLoadsBefore);

        Integer version = tx.execute(s -> payments.findById(p.getId()).orElseThrow().getVersion());
        assertThat(version).isEqualTo(1);
        assertThat(
                        jdbc.queryForList(
                                "SELECT to_status FROM payment_status_history"
                                        + " WHERE payment_id = ? ORDER BY id",
                                String.class,
                                bytes(p.getId())))
                .containsExactly("CREATED", "CANCELLED");
    }

    /**
     * The lost-update race, with two real overlapping transactions: A reads, B reads, B commits a
     * change, A commits its change. A's {@code UPDATE ... WHERE version = 0} matches nothing.
     */
    @Test
    void theSecondWriterOfARaceIsRejected() {
        Payment p = newPayment(UUID.randomUUID());
        tx.executeWithoutResult(s -> payments.save(p));
        TransactionTemplate inner = new TransactionTemplate(txManager);
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() ->
                        tx.executeWithoutResult(outer -> {
                            Payment a = payments.findById(p.getId()).orElseThrow();
                            inner.executeWithoutResult(s ->
                                    payments.findById(p.getId())
                                            .orElseThrow()
                                            .cancel(
                                                    CancellationReason.DUPLICATE,
                                                    Actor.system(),
                                                    clock.instant()));
                            a.cancel(
                                    CancellationReason.FRAUDULENT, Actor.system(), clock.instant());
                        }))
                .isInstanceOf(ObjectOptimisticLockingFailureException.class);

        CancellationReason stored =
                tx.execute(s -> payments.findById(p.getId()).orElseThrow().getCancellationReason());
        assertThat(stored).isEqualTo(CancellationReason.DUPLICATE); // the first writer wins
        assertThat(
                        jdbc.queryForList(
                                "SELECT reason FROM payment_status_history"
                                        + " WHERE payment_id = ? ORDER BY id",
                                String.class,
                                bytes(p.getId())))
                .containsExactly("created", "duplicate"); // the loser left no trace
    }

    /** The database refuses impossible rows even when the application is bypassed. */
    @Test
    void checkConstraintsRejectImpossibleRows() {
        Map<String, Map<String, Object>> violations = new LinkedHashMap<>();
        violations.put("chk_pay_amount", Map.of("amount", 0));
        violations.put("chk_pay_currency", Map.of("currency", "inr"));
        violations.put("chk_pay_authorized", Map.of("amount_authorized", 1_000_001));
        violations.put(
                "chk_pay_captured", Map.of("amount_authorized", 100, "amount_captured", 101));
        violations.put(
                "chk_pay_refunded",
                Map.of("amount_authorized", 100, "amount_captured", 50, "amount_refunded", 51));
        violations.put("chk_pay_status", Map.of("status", "PAID"));
        violations.put("chk_pay_capture_method", Map.of("capture_method", "LATER"));
        violations.put("chk_pay_method_type", Map.of("payment_method_type", "upi"));

        insertPaymentRow(Map.of()); // the base row itself is valid
        violations.forEach((constraint, override) ->
                assertThatThrownBy(() -> insertPaymentRow(override))
                        .as(constraint)
                        // MySQL error 3819 isn't in Spring's MySQL error-code table, so it
                        // surfaces as a generic DataAccessException; the message names the rule
                        .isInstanceOf(DataAccessException.class)
                        .hasMessageContaining("Check constraint '" + constraint + "'"));
    }

    @Test
    void historyRequiresAKnownActorAndAnExistingPayment() {
        byte[] paymentId = insertPaymentRow(Map.of());
        String sql =
                "INSERT INTO payment_status_history (payment_id, to_status, actor_type, created_at)"
                        + " VALUES (?, 'CREATED', ?, NOW(6))";
        jdbc.update(sql, paymentId, "SYSTEM");
        assertThatThrownBy(() -> jdbc.update(sql, paymentId, "ROOT"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_psh_actor");
        assertThatThrownBy(() -> jdbc.update(sql, bytes(UUID.randomUUID()), "SYSTEM"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_psh_payment");
    }

    private byte[] insertPaymentRow(Map<String, Object> override) {
        Map<String, Object> row = new LinkedHashMap<>();
        byte[] id = bytes(UUID.randomUUID());
        row.put("id", id);
        row.put("merchant_id", bytes(UUID.randomUUID()));
        row.put("livemode", false);
        row.put("status", "CREATED");
        row.put("amount", 1_000_000);
        row.put("currency", "INR");
        row.put("capture_method", "AUTOMATIC");
        row.put("amount_authorized", 0);
        row.put("amount_captured", 0);
        row.put("amount_refunded", 0);
        row.put("payment_method_type", "card");
        row.put("payment_method_token", "tok_success");
        row.put("expires_at", Instant.now().plus(Duration.ofMinutes(30)));
        row.put("created_at", Instant.now());
        row.put("updated_at", Instant.now());
        row.putAll(override);
        String columns = String.join(", ", row.keySet());
        String marks = row.keySet().stream().map(k -> "?").collect(Collectors.joining(", "));
        jdbc.update(
                "INSERT INTO payments (" + columns + ") VALUES (" + marks + ")",
                row.values().stream()
                        .map(v -> v instanceof Instant i ? java.sql.Timestamp.from(i) : v)
                        .toArray());
        return id;
    }

    private Payment newPayment(UUID merchantId) {
        return Payment.create(
                merchantId,
                true,
                new Payment.Details(
                        Money.of(4999, Currency.USD),
                        CaptureMethod.MANUAL,
                        "card",
                        "tok_visa",
                        "ref-1",
                        "A test payment",
                        null,
                        "{\"channel\": \"web\"}"),
                Actor.apiKey(UUID.randomUUID()),
                clock.instant(),
                Duration.ofMinutes(30));
    }
}
