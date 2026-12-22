package com.fintech.notification.repository;

import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface EmailLogRepository extends JpaRepository<EmailLog, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM EmailLog e WHERE e.id = :id")
    Optional<EmailLog> findByIdForUpdate(@Param("id") UUID id);

    List<EmailLog> findByNotificationId(UUID notificationId);

    long countByStatusIn(Collection<EmailStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("""
            SELECT e FROM EmailLog e
            WHERE e.status IN :statuses
              AND e.attempts < :maxAttempts
              AND e.nextAttemptAt <= :now
            ORDER BY e.nextAttemptAt ASC
            """)
    List<EmailLog> findDueForRetry(@Param("statuses") Collection<EmailStatus> statuses,
                                   @Param("maxAttempts") int maxAttempts,
                                   @Param("now") Instant now,
                                   Pageable pageable);
}
