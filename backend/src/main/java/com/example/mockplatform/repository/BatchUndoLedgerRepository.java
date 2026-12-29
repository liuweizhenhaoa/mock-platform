package com.example.mockplatform.repository;

import com.example.mockplatform.entity.BatchUndoLedger;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface BatchUndoLedgerRepository extends JpaRepository<BatchUndoLedger, Long> {

    Optional<BatchUndoLedger> findByBatchId(String batchId);

    /** Oldest first: callers trim everything beyond the newest UNDO_LIMIT rows. */
    List<BatchUndoLedger> findAllByOrderByIdAsc();
}
