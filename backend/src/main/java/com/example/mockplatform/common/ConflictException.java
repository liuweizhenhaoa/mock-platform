package com.example.mockplatform.common;

import java.util.List;
import java.util.Map;

/**
 * Raised before saving a rule when another user already owns an equivalent rule. The payload is
 * returned as HTTP 409 so the UI can show the other owner and offer "仍然创建".
 */
public class ConflictException extends RuntimeException {

    private final List<Map<String, Object>> conflicts;

    public ConflictException(String message, List<Map<String, Object>> conflicts) {
        super(message);
        this.conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
    }

    public List<Map<String, Object>> getConflicts() {
        return conflicts;
    }
}
