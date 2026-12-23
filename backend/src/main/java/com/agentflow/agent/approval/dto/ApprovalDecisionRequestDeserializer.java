package com.agentflow.agent.approval.dto;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Iterator;
import java.util.Map;

/** Strict allowlist deserializer rejecting unknown fields and oversized approval comments. */
public class ApprovalDecisionRequestDeserializer extends JsonDeserializer<ApprovalDecisionRequest> {
    private static final int MAX_COMMENT_LENGTH = 500;

    @Override
    public ApprovalDecisionRequest deserialize(JsonParser parser, DeserializationContext context) throws IOException {
        JsonNode node = parser.getCodec().readTree(parser);
        if (node == null || node.isNull()) {
            return ApprovalDecisionRequest.EMPTY;
        }
        if (!node.isObject()) {
            throw new BusinessException(ErrorCode.COMMON_REQUEST_BODY_INVALID, "Request body must be a JSON object");
        }
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        String comment = null;
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            if (!"comment".equals(entry.getKey())) {
                throw new BusinessException(
                        ErrorCode.COMMON_REQUEST_BODY_INVALID,
                        "Unsupported field: " + entry.getKey()
                );
            }
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                comment = null;
            } else if (!value.isTextual()) {
                throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "comment must be a string");
            } else {
                String trimmed = value.textValue().trim();
                if (trimmed.indexOf('\0') >= 0 || trimmed.length() > MAX_COMMENT_LENGTH) {
                    throw new BusinessException(
                            ErrorCode.COMMON_PARAM_INVALID,
                            "comment must contain at most 500 characters without NUL"
                    );
                }
                comment = trimmed.isEmpty() ? null : trimmed;
            }
        }
        return new ApprovalDecisionRequest(comment);
    }
}
