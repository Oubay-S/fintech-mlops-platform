package com.fintech.risk.repository;

import com.fintech.risk.domain.ReviewOutcomeOutbox;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface ReviewOutcomeOutboxRepository extends JpaRepository<ReviewOutcomeOutbox, Long> {

    long countByDeliveredAtIsNull();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT o FROM ReviewOutcomeOutbox o WHERE o.deliveredAt IS NULL ORDER BY o.createdAt ASC")
    List<ReviewOutcomeOutbox> findPendingOutcomes(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT o FROM ReviewOutcomeOutbox o WHERE o.deliveredAt IS NULL AND o.eventId NOT IN :excludedIds ORDER BY o.createdAt ASC")
    List<ReviewOutcomeOutbox> findPendingOutcomesExcluding(@Param("excludedIds") Collection<UUID> excludedIds, Pageable pageable);
}
