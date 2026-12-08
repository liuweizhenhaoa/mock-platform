package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MqRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface MqRuleRepository extends JpaRepository<MqRule, Long> {
    List<MqRule> findByTopicIdOrderByIdAsc(Long topicId);

    List<MqRule> findByTopicIdAndEnvironmentIdOrderByIdAsc(Long topicId, Long environmentId);

    List<MqRule> findByTopicIdAndEnabledTrueOrderByIdAsc(Long topicId);

    List<MqRule> findByTopicIdAndEnabledTrueAndEnvironmentIdOrderByIdAsc(Long topicId, Long environmentId);

    void deleteByTopicId(Long topicId);

    long countByEnvironmentId(Long environmentId);

    List<MqRule> findByEnabledTrueAndExpiresAtBefore(Instant cutoff);
}
