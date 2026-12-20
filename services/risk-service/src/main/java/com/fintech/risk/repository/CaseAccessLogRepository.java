package com.fintech.risk.repository;

import com.fintech.risk.domain.CaseAccessLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface CaseAccessLogRepository extends JpaRepository<CaseAccessLog, UUID> {

    List<CaseAccessLog> findByCaseIdOrderByAccessedAtDesc(UUID caseId);
}
