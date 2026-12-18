package com.fintech.transaction.repository;

import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.Wallet;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WalletRepository extends JpaRepository<Wallet, UUID> {

    Optional<Wallet> findByUserId(UUID userId);

    @Query("SELECT w.id FROM Wallet w WHERE w.userId = :userId")
    Optional<UUID> findIdByUserId(@Param("userId") UUID userId);

    boolean existsByUserId(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.id = :id")
    Optional<Wallet> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Wallet w WHERE w.userId = :userId")
    Optional<Wallet> findByUserIdForUpdate(@Param("userId") UUID userId);

    @Query("SELECT COALESCE(SUM(w.balance), 0) FROM Wallet w")
    BigDecimal sumAllBalances();

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Wallet w SET w.ownerDisplayName = :displayName, w.updatedAt = :updatedAt WHERE w.userId = :userId")
    int updateOwnerDisplayNameByUserId(
            @Param("userId") UUID userId,
            @Param("displayName") String displayName,
            @Param("updatedAt") Instant updatedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Wallet w SET w.ownerStatus = :status, w.updatedAt = :updatedAt WHERE w.userId = :userId")
    int updateOwnerStatusByUserId(
            @Param("userId") UUID userId,
            @Param("status") AccountStatus status,
            @Param("updatedAt") Instant updatedAt);
}
