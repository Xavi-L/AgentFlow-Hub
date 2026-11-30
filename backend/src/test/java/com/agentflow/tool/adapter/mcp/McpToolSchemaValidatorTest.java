package com.agentflow.tool.adapter.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class McpToolSchemaValidatorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final McpToolSchemaValidator validator = new McpToolSchemaValidator();

    @Test
    void shouldAcceptThePaymentChannelStatusQuerySchema() throws Exception {
        JsonNode schema = json("""
                {
                  "type": "object",
                  "properties": {
                    "channelCode": {
                      "type": "string",
                      "enum": ["ALIPAY", "WECHAT_PAY", "CARD_GW"],
                      "minLength": 1,
                      "maxLength": 32,
                      "description": "Payment channel code to inspect."
                    },
                    "windowMinutes": {
                      "type": "integer",
                      "minimum": 1,
                      "maximum": 1440,
                      "description": "Lookback window in minutes."
                    }
                  },
                  "required": ["channelCode"],
                  "additionalProperties": false
                }
                """);

        assertThat(validator.findViolation(schema)).isEmpty();
        assertThatCode(() -> validator.requireSupported(schema)).doesNotThrowAnyException();
    }

    @Test
    void shouldAcceptTheMerchantRiskPolicyQuerySchema() throws Exception {
        JsonNode schema = json("""
                {
                  "type": "object",
                  "properties": {
                    "orderNo": {
                      "type": "string",
                      "minLength": 1,
                      "maxLength": 64,
                      "description": "Order number to inspect."
                    },
                    "merchantCode": {
                      "type": "string",
                      "minLength": 1,
                      "maxLength": 64,
                      "description": "Merchant code to inspect."
                    }
                  },
                  "anyOf": [
                    {"required": ["orderNo"]},
                    {"required": ["merchantCode"]}
                  ],
                  "additionalProperties": false
                }
                """);

        assertThat(validator.findViolation(schema)).isEmpty();
        assertThatCode(() -> validator.requireSupported(schema)).doesNotThrowAnyException();
    }

    @Test
    void shouldRejectNonObjectRoots() throws Exception {
        assertViolation(json("\"not-an-object\""));
        assertViolation(json("[]"));
        assertViolation(json("null"));
    }

    @Test
    void shouldRejectUnsupportedTypesIncludingNumber() throws Exception {
        assertViolation(json("{\"type\":\"number\"}"));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"amount":{"type":"number"}}
                }
                """));
    }

    @Test
    void shouldRejectCompositionAndReferenceKeywords() throws Exception {
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"payload":{"$ref":"#/definitions/Payload"}}
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "oneOf":[{"required":["a"]}]
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "allOf":[{"required":["a"]}]
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{
                    "filter":{
                      "type":"object",
                      "properties":{"a":{"type":"string"}},
                      "anyOf":[{"required":["a"]}]
                    }
                  }
                }
                """));
    }

    @Test
    void shouldRejectArrayKeywordsOutsideTheSubset() throws Exception {
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{
                    "tags":{
                      "type":"array",
                      "items":{"type":"string"},
                      "contains":{"type":"string"}
                    }
                  }
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{
                    "tags":{
                      "type":"array",
                      "items":{"type":"string"},
                      "uniqueItems":true
                    }
                  }
                }
                """));
    }

    @Test
    void shouldRejectUnknownKeywords() throws Exception {
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"name":{"type":"string","pattern":"^a$"}}
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"name":{"type":"string","format":"email"}}
                }
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"name":{"type":"string"}},
                  "minProperties":1
                }
                """));
    }

    @Test
    void shouldRejectRequiredFieldsThatAreNotDeclared() throws Exception {
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{"a":{"type":"string"}},
                  "required":["b"]
                }
                """));
    }

    @Test
    void shouldRejectInvalidEnumAndBoundDefinitions() throws Exception {
        assertViolation(json("""
                {"type":"object","properties":{"c":{"type":"string","enum":[]}}}
                """));
        assertViolation(json("""
                {"type":"object","properties":{"c":{"type":"string","enum":["A","A"]}}}
                """));
        assertViolation(json("""
                {"type":"object","properties":{"c":{"type":"string","enum":["A"],"minLength":2}}}
                """));
        assertViolation(json("""
                {"type":"object","properties":{"n":{"type":"integer","minimum":10,"maximum":1}}}
                """));
        assertViolation(json("""
                {
                  "type":"object",
                  "properties":{
                    "t":{"type":"array","items":{"type":"string"},"minItems":5,"maxItems":1}
                  }
                }
                """));
    }

    @Test
    void shouldRejectExcessiveNestingDepth() {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("type", "object");
        ObjectNode current = root;
        for (int index = 0; index < 9; index++) {
            ObjectNode child = objectMapper.createObjectNode();
            child.put("type", "object");
            ObjectNode properties = objectMapper.createObjectNode();
            properties.set("child", child);
            current.set("properties", properties);
            current = child;
        }

        assertViolation(root);
    }

    @Test
    void shouldRejectExcessiveSerializedSize() {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("type", "object");
        root.put("description", "a".repeat(40000));

        assertViolation(root);
    }

    private void assertViolation(JsonNode schema) {
        assertThat(validator.findViolation(schema)).isPresent();
        assertThatThrownBy(() -> validator.requireSupported(schema))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.MCP_TOOL_SCHEMA_UNSUPPORTED)
                );
    }

    private JsonNode json(String value) throws JsonProcessingException {
        return objectMapper.readTree(value);
    }
}
