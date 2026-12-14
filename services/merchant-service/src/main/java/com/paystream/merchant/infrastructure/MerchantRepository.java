package com.paystream.merchant.infrastructure;

import com.paystream.merchant.domain.Merchant;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MerchantRepository extends JpaRepository<Merchant, UUID> {

    /**
     * {@code SELECT ... FOR UPDATE} on the merchant row. Used as a per-tenant mutex for rules that
     * span several rows ("at least one OWNER", "at most 10 active keys"): without it, two
     * concurrent transactions could each check the rule, each see it hold, and together break it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Merchant m where m.id = :id")
    Optional<Merchant> lockById(@Param("id") UUID id);
}
