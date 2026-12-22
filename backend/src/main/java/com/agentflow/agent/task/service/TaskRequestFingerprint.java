package com.agentflow.agent.task.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/** Fixed-version canonical request fingerprint used by the task idempotency boundary. */
@Component
public class TaskRequestFingerprint {
    public static final String VERSION = "agent-task-request-v1";

    private final ObjectWriter canonicalWriter;

    public TaskRequestFingerprint(ObjectMapper objectMapper) {
        Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.canonicalWriter = objectMapper.writer()
                .with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .without(SerializationFeature.INDENT_OUTPUT);
    }

    public Fingerprint calculate(long agentId, String originalInput) {
        return calculate(agentId, originalInput, null, null);
    }

    /** The legacy absent/null branch retains its exact JSON and hash; explicit selection has a new domain. */
    public Fingerprint calculate(long agentId, String originalInput, Long configVersionId) {
        return calculate(agentId, originalInput, configVersionId, null);
    }

    /** Conversation-scoped requests use a dedicated version domain while legacy single-turn hashes stay unchanged. */
    public Fingerprint calculate(long agentId, String originalInput, Long configVersionId, Long conversationId) {
        if (agentId <= 0) {
            throw new IllegalArgumentException("agentId must be positive");
        }
        Objects.requireNonNull(originalInput, "originalInput must not be null");
        Map<String, String> canonicalRequest = new TreeMap<>();
        if (conversationId != null) {
            if (conversationId <= 0) {
                throw new IllegalArgumentException("conversationId must be positive");
            }
            canonicalRequest.put("version", "agent-task-request-conversation-v1");
            canonicalRequest.put("conversationId", conversationId.toString());
        } else {
            canonicalRequest.put("version", configVersionId == null ? VERSION : "agent-task-request-config-v1");
        }
        if (configVersionId != null) {
            if (configVersionId <= 0) throw new IllegalArgumentException("configVersionId must be positive");
            canonicalRequest.put("configVersionId", configVersionId.toString());
        }
        canonicalRequest.put("agentId", Long.toString(agentId));
        canonicalRequest.put("input", originalInput);
        try {
            String canonicalJson = canonicalWriter.writeValueAsString(canonicalRequest);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String sha256 = HexFormat.of().formatHex(
                    digest.digest(canonicalJson.getBytes(StandardCharsets.UTF_8))
            );
            return new Fingerprint(canonicalJson, sha256);
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Unable to fingerprint Agent task request", ex);
        }
    }

    public record Fingerprint(String canonicalJson, String sha256) {
    }
}
