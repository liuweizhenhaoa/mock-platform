package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "mock_http_rules", indexes = {
        @Index(name = "idx_http_rule_project", columnList = "project_id")
})
@Getter
@Setter
@NoArgsConstructor
public class HttpMockRule extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id")
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(nullable = false, length = 512)
    private String path;

    @Column(nullable = false, length = 16)
    private String method = "GET";

    @Lob
    @Column(name = "match_headers")
    private String matchHeaders;

    @Lob
    @Column(name = "match_query")
    private String matchQuery;

    @Column(nullable = false)
    private int statusCode = 200;

    @Column(nullable = false, length = 128)
    private String contentType = "application/json";

    @Lob
    @Column(name = "response_body")
    private String responseBody;

    @Column(nullable = false)
    private int delayMs = 0;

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
