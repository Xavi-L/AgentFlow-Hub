package com.agentflow.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.tool.ToolDefinition;
import com.agentflow.tool.ToolSideEffectClass;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class ToolPolicyEvaluatorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ToolPolicyEvaluator evaluator = new ToolPolicyEvaluator();

    @Test
    void shouldAllowNormalReadOnlyToolAndComputeCanonicalFingerprint() throws Exception {
        ToolDefinition def = definition("order_query", ToolSideEffectClass.READ_ONLY, false, "MEDIUM");
        ToolSnapshot frozen = snapshot(def);
        JsonNode argsA = mapper.readTree("{\"b\":2,\"orderNo\":\"order_1024\"}");
        JsonNode argsB = mapper.readTree("{\"orderNo\":\"order_1024\",\"b\":2}");

        ToolPolicyEvaluation evalA = evaluator.evaluate(def, frozen, argsA);
        ToolPolicyEvaluation evalB = evaluator.evaluate(def, frozen, argsB);

        assertThat(evalA.policyVersion()).isEqualTo(ToolPolicyEvaluator.POLICY_VERSION);
        assertThat(evalA.decision()).isEqualTo(ToolPolicyDecision.ALLOW);
        assertThat(evalA.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_READ_ONLY_ALLOW);
        assertThat(evalA.inputFingerprint()).matches("^[0-9a-f]{64}$");
        assertThat(evalA.inputFingerprint()).isEqualTo(evalB.inputFingerprint());
    }

    @Test
    void shouldAllowWithWarningForLargeReadOnlyArguments() throws Exception {
        ToolDefinition def = definition("payment_log_query", ToolSideEffectClass.READ_ONLY, false, "MEDIUM");
        ObjectNode large = mapper.createObjectNode();
        large.put("orderNo", "order_1024");
        large.put("note", "a".repeat(5000));

        ToolPolicyEvaluation evaluation = evaluator.evaluate(def, snapshot(def), large);

        assertThat(evaluation.decision()).isEqualTo(ToolPolicyDecision.ALLOW_WITH_WARNING);
        assertThat(evaluation.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_LARGE_ARGUMENTS_WARNING);
    }

    @Test
    void shouldBlockNonIdempotentWriteTools() throws Exception {
        ToolDefinition def = definition("dangerous_payout", ToolSideEffectClass.NON_IDEMPOTENT_WRITE, true, "HIGH");
        JsonNode args = mapper.readTree("{\"orderNo\":\"order_1024\"}");

        ToolPolicyEvaluation evaluation = evaluator.evaluate(def, snapshot(def), args);

        assertThat(evaluation.decision()).isEqualTo(ToolPolicyDecision.BLOCK);
        assertThat(evaluation.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_NON_IDEMPOTENT_BLOCK);
    }

    @Test
    void shouldRequireApprovalForIdempotentWriteOrConfirmationOrHighPermission() throws Exception {
        JsonNode args = mapper.readTree("{\"orderNo\":\"order_1024\",\"summary\":\"Gateway timeout\"}");

        ToolDefinition idempotentWrite = definition(
                "payment_issue_ticket_create", ToolSideEffectClass.IDEMPOTENT_WRITE, true, "HIGH");
        assertThat(evaluator.evaluate(idempotentWrite, snapshot(idempotentWrite), args).decision())
                .isEqualTo(ToolPolicyDecision.REQUIRE_APPROVAL);
        assertThat(evaluator.evaluate(idempotentWrite, snapshot(idempotentWrite), args).policyCodes())
                .containsExactly(ToolPolicyEvaluator.RULE_CONFIRMATION_REQUIRED);

        ToolDefinition requiresConfirmRead = definition(
                "order_query", ToolSideEffectClass.READ_ONLY, true, "LOW");
        assertThat(evaluator.evaluate(requiresConfirmRead, snapshot(requiresConfirmRead), args).decision())
                .isEqualTo(ToolPolicyDecision.REQUIRE_APPROVAL);

        ToolDefinition highPermissionRead = definition(
                "order_query", ToolSideEffectClass.READ_ONLY, false, "HIGH");
        assertThat(evaluator.evaluate(highPermissionRead, snapshot(highPermissionRead), args).decision())
                .isEqualTo(ToolPolicyDecision.REQUIRE_APPROVAL);
    }

    @Test
    void shouldBlockSensitiveKeysCredentialsAndIllegalAmountsBeforeApproval() throws Exception {
        ToolDefinition writeTool = definition(
                "payment_issue_ticket_create", ToolSideEffectClass.IDEMPOTENT_WRITE, true, "HIGH");

        JsonNode secretKeyArg = mapper.readTree("{\"orderNo\":\"order_1024\",\"api_key\":\"plain\"}");
        ToolPolicyEvaluation keyEval = evaluator.evaluate(writeTool, snapshot(writeTool), secretKeyArg);
        assertThat(keyEval.decision()).isEqualTo(ToolPolicyDecision.BLOCK);
        assertThat(keyEval.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_SENSITIVE_ARG_CHECK);

        JsonNode bearerValueArg = mapper.readTree("{\"orderNo\":\"Bearer abcdefgh123456\"}");
        assertThat(evaluator.evaluate(writeTool, snapshot(writeTool), bearerValueArg).decision())
                .isEqualTo(ToolPolicyDecision.BLOCK);

        JsonNode skTokenArg = mapper.readTree("{\"summary\":\"leaked sk-1234567890abcdef token\"}");
        assertThat(evaluator.evaluate(writeTool, snapshot(writeTool), skTokenArg).decision())
                .isEqualTo(ToolPolicyDecision.BLOCK);

        JsonNode negativeAmount = mapper.readTree("{\"orderNo\":\"order_1024\",\"amount\":-5}");
        assertThat(evaluator.evaluate(writeTool, snapshot(writeTool), negativeAmount).decision())
                .isEqualTo(ToolPolicyDecision.BLOCK);

        JsonNode excessiveAmount = mapper.readTree("{\"orderNo\":\"order_1024\",\"refundAmount\":1000001}");
        assertThat(evaluator.evaluate(writeTool, snapshot(writeTool), excessiveAmount).decision())
                .isEqualTo(ToolPolicyDecision.BLOCK);

        JsonNode safeAmount = mapper.readTree("{\"orderNo\":\"order_1024\",\"amount\":199.00}");
        assertThat(evaluator.evaluate(writeTool, snapshot(writeTool), safeAmount).decision())
                .isEqualTo(ToolPolicyDecision.REQUIRE_APPROVAL);
    }

    private ToolDefinition definition(
            String code,
            ToolSideEffectClass sideEffectClass,
            boolean requiresConfirmation,
            String permissionLevel
    ) throws Exception {
        JsonNode schema = mapper.readTree("{\"type\":\"object\",\"properties\":{}}");
        JsonNode config = mapper.createObjectNode()
                .put("handler", "orderQueryTool")
                .put("readonly", sideEffectClass == ToolSideEffectClass.READ_ONLY);
        return new ToolDefinition(
                10L, code, code, "desc", "BUILTIN", schema, schema, config,
                3000, 0, requiresConfirmation, permissionLevel, "ACTIVE",
                null, null, null, sideEffectClass.name()
        );
    }

    private ToolSnapshot snapshot(ToolDefinition def) {
        return new ToolSnapshot(
                def.id().toString(), def.toolCode(), def.name(), def.description(),
                def.inputSchema(), "a".repeat(64), "builtin-v1", def.timeoutMs(),
                def.type(), null, null, def.effectiveSideEffectClass(),
                def.requiresConfirmation(), def.permissionLevel()
        );
    }
}
