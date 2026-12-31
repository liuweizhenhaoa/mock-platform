package com.example.mockplatform.entity;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.ResponseSequence;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /**
     * Optional downstream service this rule intercepts, as {@code host} or {@code host:port}.
     * Null/blank keeps the rule server-side only (legacy {@code /mock/**} behaviour). When set,
     * the Java agent rewrites matching outbound HTTP calls to the platform.
     */
    @Column(name = "target_host", length = 255)
    private String targetHost;

    @Column(nullable = false, length = 16)
    private String method = "GET";

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "match_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String matchHeaders;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "match_query", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String matchQuery;

    /**
     * Optional source-address condition: one literal IP, a CIDR block, or a comma separated list.
     * Null/blank means any caller. Matching always uses the TCP peer address, never
     * X-Forwarded-For.
     */
    @Column(name = "source_ips", length = 1024)
    private String sourceIps;

    /** NONE / EXACT / CONTAINS / JSON. Nullable for rows created before P0-4. */
    @Column(name = "body_match_type", length = 16)
    private String bodyMatchType = "NONE";

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "body_match_value", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String bodyMatchValue;

    /**
     * Optional JSON array of field conditions ({@code [{"path":"amount","operator":"gte",
     * "value":1000}]}). Stored as text so existing rows stay valid and keep matching by
     * method/path/headers only; null/blank means no field condition.
     */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "match_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String matchBody;

    /**
     * Optional JSON array of operator conditions over header/query/body, all ANDed. Stored as
     * text so rows created before this field stay valid and keep their previous matching.
     */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "match_conditions", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String matchConditions;

    @Convert(converter = StringListMapConverter.class)
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private Map<String, List<String>> responseHeaders = new LinkedHashMap<>();

    @Column(nullable = false)
    private int statusCode = 200;

    @Column(nullable = false, length = 128)
    private String contentType = "application/json";

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseBody;

    /**
     * Optional ordered responses. Null keeps the legacy single-response behaviour; the runtime
     * counter is deliberately not stored here (memory only, reset on restart).
     */
    @Convert(converter = ResponseSequenceConverter.class)
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_sequence", length = Integer.MAX_VALUE, columnDefinition = "text")
    private ResponseSequence responseSequence;

    @Column(nullable = false)
    private int delayMs = 0;

    /**
     * Optional connection-level failure (超时 / 断连) injected after the rule hits and after
     * {@code delayMs}. Stored as JSON text so rows created before this field keep answering
     * normally: null simply means "no fault".
     */
    @Convert(converter = FaultInjectionConverter.class)
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "fault_injection", length = Integer.MAX_VALUE, columnDefinition = "text")
    private FaultInjection faultInjection;

    @Column(nullable = false)
    private int priority = 0;

    @Column(nullable = false)
    private boolean enabled = true;

    /** Optional validity end; null is permanent. Expiry disables the rule, it is never deleted. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    /**
     * 规则责任人（R31）：自由文本工号 / 姓名 / 邮箱，留空时到期提醒回退到环境责任人 /
     * 项目负责人。属于治理信息，不进版本快照，也不影响匹配与命中。
     */
    @Column(name = "rule_owner", length = 64)
    private String owner;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    public String getBodyMatchType() {
        return bodyMatchType == null || bodyMatchType.isBlank() ? "NONE" : bodyMatchType;
    }

    public Map<String, List<String>> getResponseHeaders() {
        return responseHeaders == null ? Map.of() : responseHeaders;
    }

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
