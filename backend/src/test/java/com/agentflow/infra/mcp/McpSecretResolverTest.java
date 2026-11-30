package com.agentflow.infra.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpSecretResolverTest {

    @Test
    void shouldResolvePlatformConfiguredSecretByExactKey() {
        McpSecretResolver resolver = resolver(
                Map.of("paymentToken", "platform-value"),
                Map.of()
        );

        assertThat(resolver.resolveRequired("agentflow.mcp.secrets.paymentToken"))
                .isEqualTo("platform-value");
    }

    @Test
    void shouldResolvePlatformSecretThroughNormalizedLookup() {
        McpSecretResolver resolver = resolver(
                Map.of("my_key", "normalized-value"),
                Map.of()
        );

        assertThat(resolver.resolveRequired("agentflow.mcp.secrets.My-Key"))
                .isEqualTo("normalized-value");
    }

    @Test
    void shouldResolveOnlyTheDedicatedEnvironmentPrefix() {
        McpSecretResolver resolver = resolver(
                Map.of(),
                Map.of("AGENTFLOW_MCP_SECRET_PAYMENT_TOKEN", "env-value")
        );

        assertThat(resolver.resolveRequired("AGENTFLOW_MCP_SECRET_PAYMENT_TOKEN"))
                .isEqualTo("env-value");
        assertThatCode(() -> resolver.requireConfigured("AGENTFLOW_MCP_SECRET_PAYMENT_TOKEN"))
                .doesNotThrowAnyException();
    }

    @Test
    void shouldRejectArbitraryEnvironmentVariableNames() {
        McpSecretResolver resolver = resolver(
                Map.of(),
                Map.of("JWT_SECRET_BASE64", "must-not-be-readable")
        );

        assertInvalid(resolver, "JWT_SECRET_BASE64");
        assertInvalid(resolver, "OPENAI_API_KEY");
        assertInvalid(resolver, "AGENTFLOW_MCP_SECRET_");
        assertInvalid(resolver, "agentflow.mcp.secrets.");
        assertInvalid(resolver, "agentflow.mcp.secrets../escape");
        assertInvalid(resolver, "agentflow.mcp.secrets./absolute");
        assertInvalid(resolver, "  ");
        assertInvalid(resolver, null);
    }

    @Test
    void shouldRejectValidReferencesWithMissingOrBlankValues() {
        McpSecretResolver resolver = resolver(
                Map.of("blankToken", "   "),
                Map.of("AGENTFLOW_MCP_SECRET_MISSING", "")
        );

        assertNotConfigured(resolver, "agentflow.mcp.secrets.unknown");
        assertNotConfigured(resolver, "agentflow.mcp.secrets.blankToken");
        assertNotConfigured(resolver, "AGENTFLOW_MCP_SECRET_MISSING");
        assertNotConfigured(resolver, "AGENTFLOW_MCP_SECRET_ABSENT");
    }

    @Test
    void shouldNeverLeakResolvedSecretValuesInExceptionMessages() {
        McpSecretResolver resolver = resolver(
                Map.of("configured", "top-secret-value"),
                Map.of()
        );

        assertThatThrownBy(() -> resolver.resolveRequired("agentflow.mcp.secrets.missing"))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SECRET_NOT_CONFIGURED);
                    assertThat(exception.getMessage()).doesNotContain("top-secret-value");
                });
    }

    private static McpSecretResolver resolver(
            Map<String, String> secrets,
            Map<String, String> environment
    ) {
        McpProperties properties = new McpProperties();
        properties.setSecrets(secrets);
        return new McpSecretResolver(properties, environment::get);
    }

    private static void assertInvalid(McpSecretResolver resolver, String secretRef) {
        assertThatThrownBy(() -> resolver.resolveRequired(secretRef))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SECRET_REF_INVALID)
                );
    }

    private static void assertNotConfigured(McpSecretResolver resolver, String secretRef) {
        assertThatThrownBy(() -> resolver.resolveRequired(secretRef))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SECRET_NOT_CONFIGURED)
                );
    }
}
