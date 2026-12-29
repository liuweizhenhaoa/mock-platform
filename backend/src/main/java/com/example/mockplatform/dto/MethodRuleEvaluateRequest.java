package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Dry-run payload for the method-rule 试推演 entry: one would-be agent invocation.
 * {@code args} is the argument text in the same shape the probe reports (a JSON array
 * string); blank means "no recorded arguments". {@code environment} selects the
 * environment by code; blank selects the project default.
 */
public record MethodRuleEvaluateRequest(
        @NotBlank(message = "类名不能为空")
        @Size(max = 512, message = "类名最长 512 字符")
        String className,

        @NotBlank(message = "方法名不能为空")
        @Size(max = 256, message = "方法名最长 256 字符")
        String methodName,

        @Size(max = 20_000, message = "参数文本最长 20000 字符")
        String args,

        @Size(max = 64, message = "环境编码最长 64 字符")
        String environment
) {
}
