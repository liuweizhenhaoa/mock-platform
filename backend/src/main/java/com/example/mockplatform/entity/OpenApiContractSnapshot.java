package com.example.mockplatform.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Latest uploaded OpenAPI contract snapshot per project + environment (R35). Kept so the console
 * can re-run drift checks (contract vs current rules) without the user re-uploading the spec.
 * One snapshot per project + environment; re-sync replaces it.
 */
@Entity
@Table(name = "openapi_contract_snapshots", indexes = {
        @Index(name = "idx_contract_snapshot_target", columnList = "project_id, environment_id")
}, uniqueConstraints = @UniqueConstraint(name = "uk_contract_snapshot_target",
        columnNames = {"project_id", "environment_id"}))
@Getter
@Setter
@NoArgsConstructor
public class OpenApiContractSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    /** Raw uploaded document (JSON/YAML), stored verbatim for re-parsing. */
    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    @Column(name = "checksum", length = 64, nullable = false)
    private String checksum;

    @Column(name = "source_name", length = 255)
    private String sourceName;

    @Column(name = "operation_count", nullable = false)
    private int operationCount;

    @Column(name = "uploaded_by", length = 64)
    private String uploadedBy;

    @Column(name = "uploaded_at", nullable = false)
    private Instant uploadedAt;
}
