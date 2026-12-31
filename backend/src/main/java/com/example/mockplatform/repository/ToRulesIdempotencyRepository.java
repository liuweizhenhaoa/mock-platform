package com.example.mockplatform.repository;

import com.example.mockplatform.entity.ToRulesIdempotencyRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ToRulesIdempotencyRepository extends JpaRepository<ToRulesIdempotencyRecord, Long> {

    Optional<ToRulesIdempotencyRecord> findByProjectIdAndEnvironmentIdAndIdemKey(
            Long projectId, Long environmentId, String idemKey);
}
