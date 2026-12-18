package com.fintech.transaction.repository;

import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRequestRepository extends JpaRepository<PaymentRequest, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM PaymentRequest p WHERE p.id = :id")
    Optional<PaymentRequest> findByIdForUpdate(@Param("id") UUID id);

    @Query("SELECT p FROM PaymentRequest p WHERE p.payerId = :payerId AND p.status = :status " +
           "AND (p.status <> com.fintech.transaction.domain.PaymentRequestStatus.PENDING OR p.expiresAt > :now) " +
           "ORDER BY p.createdAt DESC")
    Page<PaymentRequest> findActiveByPayerIdAndStatus(
            @Param("payerId") UUID payerId,
            @Param("status") PaymentRequestStatus status,
            @Param("now") Instant now,
            Pageable pageable);

    @Query("SELECT p FROM PaymentRequest p WHERE p.payerId = :payerId " +
           "AND (p.status <> com.fintech.transaction.domain.PaymentRequestStatus.PENDING OR p.expiresAt > :now) " +
           "ORDER BY p.createdAt DESC")
    Page<PaymentRequest> findActiveByPayerId(
            @Param("payerId") UUID payerId,
            @Param("now") Instant now,
            Pageable pageable);

    @Query("SELECT p FROM PaymentRequest p WHERE p.requesterId = :requesterId AND p.status = :status " +
           "AND (p.status <> com.fintech.transaction.domain.PaymentRequestStatus.PENDING OR p.expiresAt > :now) " +
           "ORDER BY p.createdAt DESC")
    Page<PaymentRequest> findActiveByRequesterIdAndStatus(
            @Param("requesterId") UUID requesterId,
            @Param("status") PaymentRequestStatus status,
            @Param("now") Instant now,
            Pageable pageable);

    @Query("SELECT p FROM PaymentRequest p WHERE p.requesterId = :requesterId " +
           "AND (p.status <> com.fintech.transaction.domain.PaymentRequestStatus.PENDING OR p.expiresAt > :now) " +
           "ORDER BY p.createdAt DESC")
    Page<PaymentRequest> findActiveByRequesterId(
            @Param("requesterId") UUID requesterId,
            @Param("now") Instant now,
            Pageable pageable);

    boolean existsByRequesterIdAndPayerIdAndStatus(UUID requesterId, UUID payerId, PaymentRequestStatus status);

    Optional<PaymentRequest> findByRequesterIdAndPayerIdAndStatus(UUID requesterId, UUID payerId, PaymentRequestStatus status);

    long countByRequesterIdAndCreatedAtAfter(UUID requesterId, Instant threshold);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT p FROM PaymentRequest p WHERE p.status = 'PENDING' AND p.expiresAt < :now")
    List<PaymentRequest> findExpiredPendingRequestsForUpdate(@Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT p FROM PaymentRequest p WHERE p.status = 'PROCESSING' AND p.transferId IS NULL AND p.updatedAt < :stuckBefore")
    List<PaymentRequest> findStuckProcessingRequestsForUpdate(@Param("stuckBefore") Instant stuckBefore, Pageable pageable);
}
