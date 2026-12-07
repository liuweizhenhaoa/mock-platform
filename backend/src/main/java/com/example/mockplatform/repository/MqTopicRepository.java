package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MqTopic;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MqTopicRepository extends JpaRepository<MqTopic, Long> {
    List<MqTopic> findByProjectIdOrderByIdAsc(Long projectId);

    Optional<MqTopic> findByProjectIdAndName(Long projectId, String name);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);
}
