package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 录制转方法级规则（R40）：把一条探针录制（HTTP 出站流量的响应体）变成一条 JVM 方法级规则
 * 草稿（className#methodName，经探针拦截返回录制响应）。类名/方法名由用户指定，响应体取自
 * 录制；生成的规则 {@code source=RECORDING}、默认停用、等待探针校验。
 *
 * @param idempotencyKey 可选幂等键（1–128 位 [A-Za-z0-9._:-]），只作用于提交端点
 */
public record RecordingToMethodRuleRequest(
        @NotNull Long environmentId,
        @NotBlank @Size(max = 512) String className,
        @NotBlank @Size(max = 256) String methodName,
        @NotBlank @Pattern(regexp = "NONE|EQUALS|CONTAINS|REGEX") String argMatchType,
        @Size(max = 1024) String argMatchValue,
        @Size(max = 1024) String paramTypes,
        Integer priority,
        @Size(max = 128) String idempotencyKey
) {
}
