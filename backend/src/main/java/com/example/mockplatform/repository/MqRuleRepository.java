package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MqRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface MqRuleRepository extends JpaRepository<MqRule, Long> {
    List<MqRule> findByTopicIdOrderByIdAsc(Long topicId);

    List<MqRule> findByTopicIdAndEnabledTrueOrderByIdAsc(Long topicId);

    void deleteByTopicId(Long topicId);

    List<MqRule> findByEnabledTrueAndExpiresAtBefore(Instant cutoff);
}
