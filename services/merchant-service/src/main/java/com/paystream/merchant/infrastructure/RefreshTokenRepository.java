package com.paystream.merchant.infrastructure;

import com.paystream.merchant.domain.RefreshToken;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefreshTokenRepository extends JpaRepository<RefreshToken, UUID> {

    /** Locks the token row so two concurrent refreshes with the same token can't both succeed. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from RefreshToken t where t.tokenHash = :hash")
    Optional<RefreshToken> lockByTokenHash(@Param("hash") String tokenHash);

    @Modifying
    @Query(
            "update RefreshToken t set t.status ="
                + " com.paystream.merchant.domain.RefreshToken.Status.REVOKED where t.familyId ="
                + " :familyId and t.status ="
                + " com.paystream.merchant.domain.RefreshToken.Status.ACTIVE")
    int revokeFamily(@Param("familyId") UUID familyId);

    @Modifying
    @Query(
            "update RefreshToken t set t.status ="
                    + " com.paystream.merchant.domain.RefreshToken.Status.REVOKED where t.userId ="
                    + " :userId and t.status ="
                    + " com.paystream.merchant.domain.RefreshToken.Status.ACTIVE")
    int revokeAllForUser(@Param("userId") UUID userId);
}
