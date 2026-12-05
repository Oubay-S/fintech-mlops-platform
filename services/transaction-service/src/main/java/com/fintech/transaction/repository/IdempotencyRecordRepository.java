package com.fintech.transaction.repository;

import com.fintech.transaction.domain.IdempotencyKeyId;
import com.fintech.transaction.domain.IdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.UUID;

@Repository
public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, IdempotencyKeyId> {

    @Modifying
    @Query("DELETE FROM IdempotencyRecord i WHERE i.createdAt < :threshold")
    int deleteExpiredKeys(@Param("threshold") Instant threshold);
}
