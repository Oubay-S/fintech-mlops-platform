package com.fintech.audit.repository;

import com.fintech.audit.domain.AuditEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AuditEventRepository extends JpaRepository<AuditEvent, UUID>, JpaSpecificationExecutor<AuditEvent> {

    boolean existsByEventId(UUID eventId);

    Optional<AuditEvent> findByEventId(UUID eventId);

    List<AuditEvent> findByChainSeqGreaterThanOrderByChainSeqAsc(long afterSeq, Pageable pageable);
}
