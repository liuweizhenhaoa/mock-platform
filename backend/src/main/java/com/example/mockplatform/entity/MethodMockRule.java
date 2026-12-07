package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "mock_method_rules", indexes = {
        @Index(name = "idx_method_rule_project", columnList = "project_id")
})
@Getter
@Setter
@NoArgsConstructor
public class MethodMockRule extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(nullable = false, length = 512)
    private String className;

    @Column(nullable = false, length = 256)
    private String methodName;

    /**
     * NONE / EQUALS / CONTAINS / REGEX
     */
    @Column(nullable = false, length = 16)
    private String argMatchType = "NONE";

    @Column(name = "arg_match_value", length = 1024)
    private String argMatchValue;

    @Lob
    @Column(name = "return_json", nullable = false)
    private String returnJson;

    @Column(nullable = false)
    private int priority = 0;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
