package com.fintech.transaction.repository;

import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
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

    Page<PaymentRequest> findByPayerIdAndStatusOrderByCreatedAtDesc(UUID payerId, PaymentRequestStatus status, Pageable pageable);

    Page<PaymentRequest> findByRequesterIdAndStatusOrderByCreatedAtDesc(UUID requesterId, PaymentRequestStatus status, Pageable pageable);

    Page<PaymentRequest> findByPayerIdOrderByCreatedAtDesc(UUID payerId, Pageable pageable);

    Page<PaymentRequest> findByRequesterIdOrderByCreatedAtDesc(UUID requesterId, Pageable pageable);

    boolean existsByRequesterIdAndPayerIdAndStatus(UUID requesterId, UUID payerId, PaymentRequestStatus status);

    long countByRequesterIdAndCreatedAtAfter(UUID requesterId, Instant threshold);

    @Query("SELECT p FROM PaymentRequest p WHERE p.status = 'PENDING' AND p.expiresAt < :now")
    List<PaymentRequest> findExpiredPendingRequests(@Param("now") Instant now, Pageable pageable);
}
