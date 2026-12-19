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

import java.time.Instant;
import java.util.List;

@Repository
public interface ReviewOutcomeOutboxRepository extends JpaRepository<ReviewOutcomeOutbox, Long> {

    long countByDeliveredAtIsNull();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT o FROM ReviewOutcomeOutbox o WHERE o.deliveredAt IS NULL AND o.nextAttemptAt <= :now ORDER BY o.nextAttemptAt ASC, o.createdAt ASC")
    List<ReviewOutcomeOutbox> findDuePendingOutcomes(@Param("now") Instant now, Pageable pageable);
}
