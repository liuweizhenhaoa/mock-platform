package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "mq_rules")
@Getter
@Setter
@NoArgsConstructor
public class MqRule extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "topic_id", nullable = false)
    private Long topicId;

    /** Rules only apply to publishes in this environment; never null after migration. */
    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String name;

    /**
     * ANY / CONTAINS / REGEX
     */
    @Column(nullable = false, length = 16)
    private String matchType = "ANY";

    @Column(name = "match_value", length = 1024)
    private String matchValue;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "reply_body", nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String replyBody;

    @Column(nullable = false)
    private int delayMs = 0;

    @Column(nullable = false)
    private boolean enabled = true;

    /** Optional validity end; null is permanent. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
