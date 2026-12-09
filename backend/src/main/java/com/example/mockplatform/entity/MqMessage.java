package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "mq_messages", indexes = {
        @Index(name = "idx_mq_message_topic", columnList = "topic_id")
})
@Getter
@Setter
@NoArgsConstructor
public class MqMessage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "topic_id", nullable = false)
    private Long topicId;

    /**
     * PRODUCED / CONSUMED
     */
    @Column(nullable = false, length = 16)
    private String direction;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String content;

    @Column(length = 2048)
    private String headers;

    @Column(name = "matched_rule_id")
    private Long matchedRuleId;

    @Column(nullable = false)
    private boolean consumed = false;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
