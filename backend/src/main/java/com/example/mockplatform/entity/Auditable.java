package com.example.mockplatform.entity;

import com.example.mockplatform.security.AuditSupport;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.Column;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import lombok.Getter;
import lombok.Setter;

/**
 * Audit columns shared by mock configuration entities. Values are maintained
 * automatically from the security context; API payloads never write them.
 */
@Getter
@Setter
@MappedSuperclass
public abstract class Auditable {

    /**
     * Kept updatable so legacy rows can be backfilled to "admin"; API payloads
     * never expose a writer for this field (see @JsonProperty READ_ONLY).
     */
    @Column(name = "created_by", length = 128)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String createdBy;

    @Column(name = "updated_by", length = 128)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private String updatedBy;

    @PrePersist
    protected void stampAuditOnCreate() {
        String actor = AuditSupport.currentActor();
        if (createdBy == null || createdBy.isBlank()) {
            createdBy = actor;
        }
        if (updatedBy == null || updatedBy.isBlank()) {
            updatedBy = actor;
        }
    }

    @PreUpdate
    protected void stampAuditOnUpdate() {
        updatedBy = AuditSupport.currentActor();
    }
}
