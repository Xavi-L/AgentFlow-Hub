package com.agentflow.tool;

import java.util.Locale;

/** Explicit side-effect classification governing tool binding, policy evaluation, and approval. */
public enum ToolSideEffectClass {
    READ_ONLY,
    IDEMPOTENT_WRITE,
    NON_IDEMPOTENT_WRITE;

    public static ToolSideEffectClass fromNullable(String raw) {
        if (raw == null || raw.isBlank()) {
            return READ_ONLY;
        }
        return ToolSideEffectClass.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    }

    public static boolean isValid(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "READ_ONLY", "IDEMPOTENT_WRITE", "NON_IDEMPOTENT_WRITE" -> true;
            default -> false;
        };
    }

    public boolean isWrite() {
        return this != READ_ONLY;
    }
}
