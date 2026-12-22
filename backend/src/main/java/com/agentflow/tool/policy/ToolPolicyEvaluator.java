package com.agentflow.tool.policy;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.tool.ToolDefinition;
import com.agentflow.tool.ToolSideEffectClass;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Minimal deterministic ToolPolicy evaluator (tool-policy-v1).
 *
 * <p>Always executes strictly AFTER ToolRuntime hard validation (active definition, snapshot
 * membership, inputSchemaHash, and JSON Schema argument validation) and strictly BEFORE executor
 * dispatch. Policy cannot override or relax any hard validation failure.
 */
@Component
public class ToolPolicyEvaluator {
    public static final String POLICY_VERSION = "tool-policy-v1";
    public static final String RULE_NON_IDEMPOTENT_BLOCK = "RULE_NON_IDEMPOTENT_BLOCK";
    public static final String RULE_SENSITIVE_ARG_CHECK = "RULE_SENSITIVE_ARG_CHECK";
    public static final String RULE_CONFIRMATION_REQUIRED = "RULE_CONFIRMATION_REQUIRED";
    public static final String RULE_LARGE_ARGUMENTS_WARNING = "RULE_LARGE_ARGUMENTS_WARNING";
    public static final String RULE_READ_ONLY_ALLOW = "RULE_READ_ONLY_ALLOW";

    private static final int LARGE_ARGUMENT_WARNING_BYTES = 4096;
    private static final BigDecimal MAX_SAFE_AMOUNT = new BigDecimal("1000000");

    private static final Set<String> FORBIDDEN_SENSITIVE_KEYS = Set.of(
            "apikey",
            "xapikey",
            "password",
            "passwd",
            "secret",
            "secretref",
            "clientsecret",
            "accesstoken",
            "refreshtoken",
            "authorization",
            "proxyauthorization",
            "privatekey",
            "bearertoken",
            "cookie",
            "setcookie"
    );

    private static final Set<String> BOUNDED_AMOUNT_KEYS = Set.of(
            "amount",
            "refundamount",
            "paymentamount",
            "transferamount",
            "payoutamount"
    );

    private static final Pattern CREDENTIAL_VALUE_PATTERN = Pattern.compile(
            "(?i)(?:\\bBearer\\s+[A-Za-z0-9._~+/=-]{8,}"
                    + "|\\bsk-[A-Za-z0-9_-]{12,}"
                    + "|\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}"
                    + "|-----BEGIN\\s+[A-Z0-9 ]*PRIVATE KEY-----"
                    + "|\\b(?:api[_-]?key|access[_-]?token|client[_-]?secret|password|secret)\\s*[:=]\\s*\\S+)"
    );

    public ToolPolicyEvaluation evaluate(ToolDefinition current, ToolSnapshot frozen, JsonNode arguments) {
        Objects.requireNonNull(current, "current tool definition must not be null");
        JsonNode normalizedArgs = arguments == null ? JsonNodeFactory.instance.objectNode() : arguments;
        String canonicalArgs = ConfigCanonicalJson.canonicalJson(normalizedArgs);
        String fingerprint = ConfigCanonicalJson.sha256(normalizedArgs);

        ToolSideEffectClass sideEffectClass = resolveEffectiveSideEffect(current, frozen);
        boolean requiresConfirmation = current.requiresConfirmation()
                || (frozen != null && frozen.effectiveRequiresConfirmation());
        String permissionLevel = resolveEffectivePermissionLevel(current, frozen);

        List<String> blockCodes = new ArrayList<>();
        if (sideEffectClass == ToolSideEffectClass.NON_IDEMPOTENT_WRITE) {
            blockCodes.add(RULE_NON_IDEMPOTENT_BLOCK);
        }
        if (hasSensitiveOrOutOfBoundsArgument(normalizedArgs)) {
            blockCodes.add(RULE_SENSITIVE_ARG_CHECK);
        }
        if (!blockCodes.isEmpty()) {
            String reason = blockCodes.contains(RULE_NON_IDEMPOTENT_BLOCK)
                    && blockCodes.contains(RULE_SENSITIVE_ARG_CHECK)
                    ? "Non-idempotent write tool and sensitive/boundary argument policy violation blocked"
                    : blockCodes.contains(RULE_NON_IDEMPOTENT_BLOCK)
                    ? "Non-idempotent write tools are blocked by policy"
                    : "Tool arguments violated sensitive or boundary policy check";
            return new ToolPolicyEvaluation(
                    POLICY_VERSION,
                    ToolPolicyDecision.BLOCK,
                    blockCodes,
                    reason,
                    fingerprint
            );
        }

        if (requiresConfirmation
                || sideEffectClass == ToolSideEffectClass.IDEMPOTENT_WRITE
                || "HIGH".equalsIgnoreCase(permissionLevel)) {
            return new ToolPolicyEvaluation(
                    POLICY_VERSION,
                    ToolPolicyDecision.REQUIRE_APPROVAL,
                    List.of(RULE_CONFIRMATION_REQUIRED),
                    "Tool invocation requires human approval before execution",
                    fingerprint
            );
        }

        if (canonicalArgs.getBytes(StandardCharsets.UTF_8).length > LARGE_ARGUMENT_WARNING_BYTES) {
            return new ToolPolicyEvaluation(
                    POLICY_VERSION,
                    ToolPolicyDecision.ALLOW_WITH_WARNING,
                    List.of(RULE_LARGE_ARGUMENTS_WARNING),
                    "Read-only tool invocation allowed with large argument payload warning",
                    fingerprint
            );
        }

        return new ToolPolicyEvaluation(
                POLICY_VERSION,
                ToolPolicyDecision.ALLOW,
                List.of(RULE_READ_ONLY_ALLOW),
                "Read-only tool invocation allowed by policy",
                fingerprint
        );
    }

    private static ToolSideEffectClass resolveEffectiveSideEffect(ToolDefinition current, ToolSnapshot frozen) {
        ToolSideEffectClass currentClass = ToolSideEffectClass.fromNullable(current.effectiveSideEffectClass());
        ToolSideEffectClass frozenClass = frozen == null
                ? ToolSideEffectClass.READ_ONLY
                : ToolSideEffectClass.fromNullable(frozen.effectiveSideEffectClass());
        // Fail closed toward the stricter classification if they ever differ.
        if (currentClass == ToolSideEffectClass.NON_IDEMPOTENT_WRITE
                || frozenClass == ToolSideEffectClass.NON_IDEMPOTENT_WRITE) {
            return ToolSideEffectClass.NON_IDEMPOTENT_WRITE;
        }
        if (currentClass == ToolSideEffectClass.IDEMPOTENT_WRITE
                || frozenClass == ToolSideEffectClass.IDEMPOTENT_WRITE) {
            return ToolSideEffectClass.IDEMPOTENT_WRITE;
        }
        return ToolSideEffectClass.READ_ONLY;
    }

    private static String resolveEffectivePermissionLevel(ToolDefinition current, ToolSnapshot frozen) {
        if ("HIGH".equalsIgnoreCase(current.permissionLevel())
                || (frozen != null && "HIGH".equalsIgnoreCase(frozen.effectivePermissionLevel()))) {
            return "HIGH";
        }
        return current.permissionLevel() == null || current.permissionLevel().isBlank()
                ? "MEDIUM"
                : current.permissionLevel();
    }

    private static boolean hasSensitiveOrOutOfBoundsArgument(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String normalizedKey = normalizeKey(entry.getKey());
                if (FORBIDDEN_SENSITIVE_KEYS.contains(normalizedKey)) {
                    return true;
                }
                JsonNode val = entry.getValue();
                if (BOUNDED_AMOUNT_KEYS.contains(normalizedKey) && isIllegalAmount(val)) {
                    return true;
                }
                if (hasSensitiveOrOutOfBoundsArgument(val)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (hasSensitiveOrOutOfBoundsArgument(item)) {
                    return true;
                }
            }
            return false;
        }
        if (node.isTextual()) {
            return CREDENTIAL_VALUE_PATTERN.matcher(node.textValue()).find();
        }
        return false;
    }

    private static boolean isIllegalAmount(JsonNode value) {
        if (value == null || value.isNull()) {
            return false;
        }
        BigDecimal numeric = null;
        if (value.isNumber()) {
            numeric = value.decimalValue();
        } else if (value.isTextual()) {
            try {
                numeric = new BigDecimal(value.textValue().trim());
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        if (numeric == null) {
            return false;
        }
        return numeric.compareTo(BigDecimal.ZERO) < 0 || numeric.compareTo(MAX_SAFE_AMOUNT) > 0;
    }

    private static String normalizeKey(String key) {
        return key == null ? "" : key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }
}
