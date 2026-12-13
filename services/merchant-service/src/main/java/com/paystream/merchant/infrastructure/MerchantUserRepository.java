package com.paystream.merchant.infrastructure;

import com.paystream.merchant.domain.MerchantUser;
import com.paystream.merchant.domain.Role;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface MerchantUserRepository extends JpaRepository<MerchantUser, UUID> {

    Optional<MerchantUser> findByEmail(String normalizedEmail);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from MerchantUser u where u.id = :id")
    Optional<MerchantUser> lockById(@Param("id") UUID id);

    /** Tenant-scoped lookup: another merchant's user is simply "not found". */
    Optional<MerchantUser> findByIdAndMerchantId(UUID id, UUID merchantId);

    List<MerchantUser> findByMerchantIdOrderByCreatedAtAsc(UUID merchantId);

    long countByMerchantIdAndRoleAndStatus(UUID merchantId, Role role, MerchantUser.Status status);
}
