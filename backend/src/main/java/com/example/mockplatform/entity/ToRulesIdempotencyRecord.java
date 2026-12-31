package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * 录制批量转规则提交端点的幂等记录（R25）。
 *
 * <p>同一项目 + 环境 + 幂等键只落一行：首次提交在同一事务里写规则并保存响应快照；重跑携带
 * 同一个键时直接回放快照（不重复生成，duplicate 策略也安全）。同键不同请求指纹拒绝 409。
 */
@Entity
@Table(name = "to_rules_idempotency", uniqueConstraints = {
        @UniqueConstraint(name = "uk_to_rules_idem", columnNames = {"project_id", "environment_id", "idem_key"})
})
@Getter
@Setter
@NoArgsConstructor
public class ToRulesIdempotencyRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(name = "idem_key", nullable = false, length = 128)
    private String idemKey;

    @Column(nullable = false, length = 64)
    private String fingerprint;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_json", nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
}
