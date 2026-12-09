package com.example.mockplatform.repository;

import com.example.mockplatform.entity.AgentStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AgentStatusRepository extends JpaRepository<AgentStatus, Long> {

    Optional<AgentStatus> findByProjectIdAndAgentId(Long projectId, String agentId);

    List<AgentStatus> findByProjectIdOrderByLastHeartbeatAtDesc(Long projectId);

    void deleteByProjectId(Long projectId);

    long deleteByLastHeartbeatAtBefore(Instant cutoff);
}
