package com.paystream.merchant.infrastructure;

import com.paystream.common.apikey.ApiKeyMode;
import com.paystream.merchant.domain.ApiKey;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ApiKeyRepository extends JpaRepository<ApiKey, UUID> {

    Optional<ApiKey> findByKeyPrefix(String keyPrefix);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select k from ApiKey k where k.id = :id and k.merchantId = :merchantId")
    Optional<ApiKey> lockByIdAndMerchantId(
            @Param("id") UUID id, @Param("merchantId") UUID merchantId);

    List<ApiKey> findByMerchantIdOrderByCreatedAtDesc(UUID merchantId);

    /** Keys that still authenticate: ACTIVE, or EXPIRING and not yet past their expiry. */
    @Query(
            "select count(k) from ApiKey k where k.merchantId = :merchantId and k.mode = :mode"
                    + " and (k.status = com.paystream.merchant.domain.ApiKey.Status.ACTIVE"
                    + " or (k.status = com.paystream.merchant.domain.ApiKey.Status.EXPIRING"
                    + " and k.expiresAt > :now))")
    long countUsable(
            @Param("merchantId") UUID merchantId,
            @Param("mode") ApiKeyMode mode,
            @Param("now") Instant now);

    /**
     * Throttled "last used" stamp: a write at most once per {@code threshold} per key, however many
     * requests use it. The condition is in the WHERE clause, so concurrent callers can't
     * double-write and no prior read is needed.
     */
    @Modifying
    @Query(
            "update ApiKey k set k.lastUsedAt = :now where k.id = :id"
                    + " and (k.lastUsedAt is null or k.lastUsedAt < :threshold)")
    int touchLastUsed(
            @Param("id") UUID id, @Param("now") Instant now, @Param("threshold") Instant threshold);
}
