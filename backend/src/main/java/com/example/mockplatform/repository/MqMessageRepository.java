package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MqMessage;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MqMessageRepository extends JpaRepository<MqMessage, Long> {
    List<MqMessage> findTop200ByTopicIdOrderByIdDesc(Long topicId);

    List<MqMessage> findByTopicIdAndConsumedFalseOrderByIdAsc(Long topicId);

    void deleteByTopicId(Long topicId);
}
