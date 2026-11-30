package com.agentflow.infra.mcp;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Resolves a persisted {@code secret_ref} reference into an in-memory secret value. Only two
 * deployment-owned namespaces are accepted; arbitrary environment variables, files, or config keys
 * are rejected. Resolved values are never logged or embedded in exception messages.
 */
public class McpSecretResolver {

    static final String PLATFORM_PREFIX = "agentflow.mcp.secrets.";
    static final String ENV_PREFIX = "AGENTFLOW_MCP_SECRET_";

    private static final Pattern PLATFORM_KEY = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$");
    private static final Pattern ENV_KEY = Pattern.compile("^[A-Z0-9_]{1,96}$");

    private final McpProperties properties;
    private final Function<String, String> envLookup;

    public McpSecretResolver(McpProperties properties, Function<String, String> envLookup) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.envLookup = Objects.requireNonNull(envLookup, "envLookup must not be null");
    }

    public McpSecretResolver(McpProperties properties) {
        this(properties, System::getenv);
    }

    public String resolveRequired(String secretRef) {
        if (secretRef == null || secretRef.isBlank()) {
            throw new BusinessException(ErrorCode.MCP_SECRET_REF_INVALID);
        }

        String value;
        if (secretRef.startsWith(PLATFORM_PREFIX)) {
            String key = secretRef.substring(PLATFORM_PREFIX.length());
            if (!PLATFORM_KEY.matcher(key).matches()) {
                throw new BusinessException(ErrorCode.MCP_SECRET_REF_INVALID);
            }
            value = lookupPlatform(key);
        } else if (secretRef.startsWith(ENV_PREFIX)) {
            String key = secretRef.substring(ENV_PREFIX.length());
            if (!ENV_KEY.matcher(key).matches()) {
                throw new BusinessException(ErrorCode.MCP_SECRET_REF_INVALID);
            }
            value = envLookup.apply(secretRef);
        } else {
            throw new BusinessException(ErrorCode.MCP_SECRET_REF_INVALID);
        }

        if (value == null || value.isBlank()) {
            throw new BusinessException(ErrorCode.MCP_SECRET_NOT_CONFIGURED);
        }
        return value;
    }

    public void requireConfigured(String secretRef) {
        resolveRequired(secretRef);
    }

    private String lookupPlatform(String key) {
        String value = properties.getSecrets().get(key);
        if (value != null) {
            return value;
        }
        String normalized = key.toLowerCase(Locale.ROOT).replace('-', '_');
        if (!normalized.equals(key)) {
            return properties.getSecrets().get(normalized);
        }
        return null;
    }
}
