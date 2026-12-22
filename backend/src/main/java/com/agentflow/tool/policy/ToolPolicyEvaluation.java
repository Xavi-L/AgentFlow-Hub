package com.agentflow.tool.policy;

import java.util.List;
import java.util.Objects;

/** Immutable deterministic result of evaluating one hard-validated tool invocation against ToolPolicy. */
public record ToolPolicyEvaluation(
        String policyVersion,
        ToolPolicyDecision decision,
        List<String> policyCodes,
        String safeReason,
        String inputFingerprint
) {
    public ToolPolicyEvaluation {
        if (policyVersion == null || policyVersion.isBlank()) {
            throw new IllegalArgumentException("policyVersion must not be blank");
        }
        Objects.requireNonNull(decision, "decision must not be null");
        policyCodes = List.copyOf(Objects.requireNonNull(policyCodes, "policyCodes must not be null"));
        if (policyCodes.isEmpty() || policyCodes.stream().anyMatch(code -> code == null || code.isBlank())) {
            throw new IllegalArgumentException("policyCodes must be a non-empty list of non-blank codes");
        }
        if (safeReason == null || safeReason.isBlank() || safeReason.length() > 500) {
            throw new IllegalArgumentException("safeReason must be non-blank and at most 500 characters");
        }
        if (inputFingerprint == null || !inputFingerprint.matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException("inputFingerprint must be a 64-character lowercase SHA-256 hex digest");
        }
    }
}
