package com.example.mockplatform.dto;

import jakarta.validation.constraints.Size;

/**
 * 设置 / 清除规则责任人（R31）。{@code owner} 为空字符串或 null 表示清除显式责任人，
 * 到期提醒随之回退到环境责任人 / 项目负责人。
 */
public record HttpRuleOwnerRequest(@Size(max = 64) String owner) {
}
