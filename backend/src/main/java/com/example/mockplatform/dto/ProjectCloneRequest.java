package com.example.mockplatform.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Optional overrides for cloning a project. Missing values get a unique {@code -copy} code and a
 * "（副本）" name. The full portable configuration (environments, HTTP/method/MQ rules) is copied;
 * cache, messages, logs and rule templates are not.
 */
public record ProjectCloneRequest(
        @Size(max = 64)
        @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '_' or '-'")
        String code,
        @Size(max = 128) String name
) {
}
