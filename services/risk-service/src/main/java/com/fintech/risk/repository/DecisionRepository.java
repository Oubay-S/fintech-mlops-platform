package com.fintech.risk.repository;

import com.fintech.risk.domain.Decision;
import com.fintech.risk.domain.DecisionReasonCode;
import com.fintech.risk.domain.RiskDecisionType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface DecisionRepository extends JpaRepository<Decision, UUID> {

    Optional<Decision> findBySubjectId(UUID subjectId);

    long countByDecision(RiskDecisionType decision);

    long countByReasonCode(DecisionReasonCode reasonCode);

    long countByDegradedTrue();

    long countByScoredTrue();
}
