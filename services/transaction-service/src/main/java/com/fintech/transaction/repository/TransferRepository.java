package com.fintech.transaction.repository;

import com.fintech.transaction.domain.Transfer;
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
public interface TransferRepository extends JpaRepository<Transfer, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM Transfer t WHERE t.id = :id")
    Optional<Transfer> findByIdForUpdate(@Param("id") UUID id);

    boolean existsByPaymentRequestId(UUID paymentRequestId);

    Optional<Transfer> findFirstByPaymentRequestIdOrderByCreatedAtDesc(UUID paymentRequestId);

    long countBySenderIdOrReceiverId(UUID senderId, UUID receiverId);

    @Query("SELECT t FROM Transfer t WHERE t.senderId = :userId OR t.receiverId = :userId ORDER BY t.createdAt DESC")
    Page<Transfer> findBySenderIdOrReceiverIdOrderByCreatedAtDesc(@Param("userId") UUID userId, Pageable pageable);

    @Query("SELECT t FROM Transfer t WHERE t.status = 'PROCESSING' AND t.updatedAt < :threshold ORDER BY t.updatedAt ASC")
    List<Transfer> findStuckProcessingTransfers(@Param("threshold") Instant threshold, Pageable pageable);

    @Query("SELECT t FROM Transfer t WHERE t.senderId = :userId OR t.receiverId = :userId ORDER BY t.createdAt DESC")
    List<Transfer> findRecentTransfersByUser(@Param("userId") UUID userId, Pageable pageable);
}
