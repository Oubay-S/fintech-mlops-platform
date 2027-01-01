package com.fintech.risk.repository;

import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface ReviewCaseRepository extends JpaRepository<ReviewCase, UUID>, JpaSpecificationExecutor<ReviewCase> {

    Optional<ReviewCase> findByDecisionId(UUID decisionId);

    Optional<ReviewCase> findByTransferId(UUID transferId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT c FROM ReviewCase c WHERE c.id = :id")
    Optional<ReviewCase> findByIdForUpdate(@Param("id") UUID id);

    @Override
    @EntityGraph(attributePaths = "decision")
    Page<ReviewCase> findAll(Specification<ReviewCase> spec, Pageable pageable);

    @EntityGraph(attributePaths = "decision")
    Page<ReviewCase> findByResolvedByOrderByResolvedAtDesc(UUID resolvedBy, Pageable pageable);

    long countByStatusIn(Collection<ReviewCaseStatus> statuses);

    long countByStatusInAndPriorityGreaterThanEqual(Collection<ReviewCaseStatus> statuses, int minPriority);

    long countByStatusInAndPriorityBetween(Collection<ReviewCaseStatus> statuses, int minPriority, int maxPriority);

    long countByStatusInAndPriorityLessThan(Collection<ReviewCaseStatus> statuses, int maxPriorityExclusive);

    @Query("SELECT MIN(c.createdAt) FROM ReviewCase c WHERE c.status IN :statuses")
    Optional<Instant> findOldestCreatedAtByStatusIn(@Param("statuses") Collection<ReviewCaseStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT c FROM ReviewCase c WHERE c.status IN ('OPEN', 'CLAIMED') AND c.deadline < :now ORDER BY c.deadline ASC")
    List<ReviewCase> findExpiredCasesForUpdate(@Param("now") Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints({
            @QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2")
    })
    @Query("SELECT c FROM ReviewCase c WHERE c.status = 'CLAIMED' AND c.claimedAt < :threshold ORDER BY c.claimedAt ASC")
    List<ReviewCase> findExpiredClaimsForUpdate(@Param("threshold") Instant threshold, Pageable pageable);
}
