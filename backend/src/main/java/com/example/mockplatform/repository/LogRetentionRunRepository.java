package com.example.mockplatform.repository;

import com.example.mockplatform.entity.LogRetentionRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface LogRetentionRunRepository extends JpaRepository<LogRetentionRun, Long> {

    List<LogRetentionRun> findTop20ByOrderByIdDesc();
}
