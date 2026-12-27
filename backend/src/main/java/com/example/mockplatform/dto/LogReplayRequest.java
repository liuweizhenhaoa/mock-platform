package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/** One or more invocation logs to replay; a single replay is a batch of one. */
public record LogReplayRequest(
        @NotEmpty(message = "请选择至少一条日志")
        @Size(max = 50, message = "单次最多重放 50 条日志")
        List<Long> logIds
) {
}
