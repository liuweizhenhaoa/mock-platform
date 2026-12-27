package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** Body of the batch rollback preview / execute endpoints. */
public record BatchUndoRequest(
        @NotBlank(message = "请提供要回滚的批次号") @Size(max = 64) String batchId
) {
}
