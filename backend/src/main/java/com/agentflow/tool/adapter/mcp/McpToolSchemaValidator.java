package com.agentflow.tool.adapter.mcp;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Validates a remote MCP {@code inputSchema} against the exact JSON Schema subset understood by
 * {@code ToolArgumentValidator}. Anything outside the allowlisted keywords is rejected so remote
 * servers cannot smuggle in unsupported semantics.
 */
@Component
public class McpToolSchemaValidator {

    static final int MAX_SCHEMA_BYTES = 32768;
    static final int MAX_DEPTH = 8;

    private static final Set<String> TOP_LEVEL_OBJECT_KEYWORDS = Set.of(
            "type", "properties", "required", "additionalProperties", "anyOf",
            "description", "title", "$schema"
    );
    private static final Set<String> OBJECT_KEYWORDS = Set.of(
            "type", "properties", "required", "additionalProperties", "description", "title"
    );
    private static final Set<String> STRING_KEYWORDS = Set.of(
            "type", "minLength", "maxLength", "enum", "default", "description", "title"
    );
    private static final Set<String> INTEGER_KEYWORDS = Set.of(
            "type", "minimum", "maximum", "default", "description", "title"
    );
    private static final Set<String> ARRAY_KEYWORDS = Set.of(
            "type", "items", "minItems", "maxItems", "description", "title"
    );

    public Optional<String> findViolation(JsonNode schema) {
        try {
            validateRoot(schema);
            return Optional.empty();
        } catch (SchemaViolation violation) {
            return Optional.of(violation.getMessage());
        }
    }

    public void requireSupported(JsonNode schema) {
        findViolation(schema).ifPresent(reason -> {
            throw new BusinessException(ErrorCode.MCP_TOOL_SCHEMA_UNSUPPORTED, reason);
        });
    }

    private void validateRoot(JsonNode schema) {
        if (schema == null || !schema.isObject()) {
            throw violation("MCP tool input schema must be a JSON object");
        }
        int serializedBytes = schema.toString().getBytes(StandardCharsets.UTF_8).length;
        if (serializedBytes > MAX_SCHEMA_BYTES) {
            throw violation("MCP tool input schema exceeds the maximum serialized size");
        }
        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual() || !"object".equals(typeNode.textValue())) {
            throw violation("MCP tool input schema root type must be object");
        }
        validateObjectSchema(schema, 1, true);
    }

    private void validateObjectSchema(JsonNode schema, int depth, boolean topLevel) {
        requireDepth(depth);
        rejectUnknownKeywords(schema, topLevel ? TOP_LEVEL_OBJECT_KEYWORDS : OBJECT_KEYWORDS);

        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual() || !"object".equals(typeNode.textValue())) {
            throw violation("object schema must declare type object");
        }
        validateDescriptionAndTitle(schema);
        if (topLevel) {
            validateTextual(schema, "$schema");
        }

        Set<String> declaredProperties = new HashSet<>();
        JsonNode propertiesNode = schema.get("properties");
        if (propertiesNode != null) {
            if (!propertiesNode.isObject()) {
                throw violation("properties must be an object");
            }
            Iterator<Map.Entry<String, JsonNode>> properties = propertiesNode.fields();
            while (properties.hasNext()) {
                Map.Entry<String, JsonNode> property = properties.next();
                String name = property.getKey();
                if (name == null || name.isBlank()) {
                    throw violation("property names must be nonblank strings");
                }
                declaredProperties.add(name);
                validateNode(property.getValue(), depth + 1);
            }
        }

        JsonNode requiredNode = schema.get("required");
        if (requiredNode != null) {
            if (!requiredNode.isArray()) {
                throw violation("required must be an array");
            }
            for (JsonNode entry : requiredNode) {
                if (!entry.isTextual() || entry.textValue().isBlank()) {
                    throw violation("required entries must be nonblank strings");
                }
                if (!declaredProperties.contains(entry.textValue())) {
                    throw violation(
                            "required field is not declared in properties: " + entry.textValue()
                    );
                }
            }
        }

        JsonNode additionalProperties = schema.get("additionalProperties");
        if (additionalProperties != null && !additionalProperties.isBoolean()) {
            throw violation("additionalProperties must be boolean");
        }

        if (topLevel) {
            validateTopLevelAnyOf(schema, declaredProperties);
        }
    }

    private void validateTopLevelAnyOf(JsonNode schema, Set<String> declaredProperties) {
        JsonNode anyOfNode = schema.get("anyOf");
        if (anyOfNode == null) {
            return;
        }
        if (!anyOfNode.isArray() || anyOfNode.isEmpty()) {
            throw violation("anyOf must be a nonempty array");
        }
        for (JsonNode branch : anyOfNode) {
            if (branch == null || !branch.isObject() || branch.size() != 1 || !branch.has("required")) {
                throw violation("anyOf branches must contain only required");
            }
            JsonNode requiredNode = branch.get("required");
            if (!requiredNode.isArray() || requiredNode.isEmpty()) {
                throw violation("anyOf required must be a nonempty array");
            }
            for (JsonNode entry : requiredNode) {
                if (!entry.isTextual() || entry.textValue().isBlank()) {
                    throw violation("anyOf required entries must be nonblank strings");
                }
                if (!declaredProperties.contains(entry.textValue())) {
                    throw violation(
                            "anyOf required field is not declared in properties: "
                                    + entry.textValue()
                    );
                }
            }
        }
    }

    private void validateNode(JsonNode schema, int depth) {
        requireDepth(depth);
        if (schema == null || !schema.isObject()) {
            throw violation("property schema must be a JSON object");
        }
        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual()) {
            throw violation("schema must declare one supported textual type");
        }
        switch (typeNode.textValue()) {
            case "object" -> validateObjectSchema(schema, depth, false);
            case "string" -> validateStringSchema(schema, depth);
            case "integer" -> validateIntegerSchema(schema, depth);
            case "array" -> validateArraySchema(schema, depth);
            default -> throw violation("unsupported schema type: " + typeNode.textValue());
        }
    }

    private void validateStringSchema(JsonNode schema, int depth) {
        requireDepth(depth);
        rejectUnknownKeywords(schema, STRING_KEYWORDS);

        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual() || !"string".equals(typeNode.textValue())) {
            throw violation("string schema must declare type string");
        }

        Long minimumLength = optionalNonNegativeInteger(schema, "minLength");
        Long maximumLength = optionalNonNegativeInteger(schema, "maxLength");
        if (minimumLength != null && maximumLength != null && maximumLength < minimumLength) {
            throw violation("maxLength must not be less than minLength");
        }

        JsonNode enumNode = schema.get("enum");
        if (enumNode != null) {
            if (!enumNode.isArray() || enumNode.isEmpty()) {
                throw violation("enum must be a nonempty array");
            }
            Set<String> seen = new HashSet<>();
            for (JsonNode entry : enumNode) {
                if (!entry.isTextual()) {
                    throw violation("enum entries must be strings");
                }
                String value = entry.textValue();
                if (!seen.add(value)) {
                    throw violation("enum entries must be unique");
                }
                int length = value.codePointCount(0, value.length());
                if (minimumLength != null && length < minimumLength) {
                    throw violation("enum entry is shorter than minLength");
                }
                if (maximumLength != null && length > maximumLength) {
                    throw violation("enum entry is longer than maxLength");
                }
            }
        }

        JsonNode defaultValue = schema.get("default");
        if (defaultValue != null && !defaultValue.isTextual()) {
            throw violation("string default must be a string");
        }
        validateDescriptionAndTitle(schema);
    }

    private void validateIntegerSchema(JsonNode schema, int depth) {
        requireDepth(depth);
        rejectUnknownKeywords(schema, INTEGER_KEYWORDS);

        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual() || !"integer".equals(typeNode.textValue())) {
            throw violation("integer schema must declare type integer");
        }

        Long minimum = optionalInteger(schema, "minimum");
        Long maximum = optionalInteger(schema, "maximum");
        if (minimum != null && maximum != null && maximum < minimum) {
            throw violation("maximum must not be less than minimum");
        }

        JsonNode defaultValue = schema.get("default");
        if (defaultValue != null && !defaultValue.isIntegralNumber()) {
            throw violation("integer default must be an integer");
        }
        validateDescriptionAndTitle(schema);
    }

    private void validateArraySchema(JsonNode schema, int depth) {
        requireDepth(depth);
        rejectUnknownKeywords(schema, ARRAY_KEYWORDS);

        JsonNode typeNode = schema.get("type");
        if (typeNode == null || !typeNode.isTextual() || !"array".equals(typeNode.textValue())) {
            throw violation("array schema must declare type array");
        }

        JsonNode itemsNode = schema.get("items");
        if (itemsNode == null || !itemsNode.isObject()) {
            throw violation("items must be one schema object");
        }
        JsonNode itemType = itemsNode.get("type");
        if (itemType == null || !itemType.isTextual() || !"string".equals(itemType.textValue())) {
            throw violation("items must declare type string");
        }
        validateStringSchema(itemsNode, depth + 1);

        Long minimumItems = optionalNonNegativeInteger(schema, "minItems");
        Long maximumItems = optionalNonNegativeInteger(schema, "maxItems");
        if (minimumItems != null && maximumItems != null && maximumItems < minimumItems) {
            throw violation("maxItems must not be less than minItems");
        }
        validateDescriptionAndTitle(schema);
    }

    private static void rejectUnknownKeywords(JsonNode schema, Set<String> allowedKeywords) {
        Iterator<String> fieldNames = schema.fieldNames();
        while (fieldNames.hasNext()) {
            String fieldName = fieldNames.next();
            if (!allowedKeywords.contains(fieldName)) {
                throw violation("unsupported schema keyword: " + fieldName);
            }
        }
    }

    private static void validateDescriptionAndTitle(JsonNode schema) {
        validateTextual(schema, "description");
        validateTextual(schema, "title");
    }

    private static void validateTextual(JsonNode schema, String field) {
        JsonNode node = schema.get(field);
        if (node != null && !node.isTextual()) {
            throw violation(field + " must be a string");
        }
    }

    private static Long optionalNonNegativeInteger(JsonNode schema, String field) {
        Long value = optionalInteger(schema, field);
        if (value != null && value < 0) {
            throw violation(field + " must be nonnegative");
        }
        return value;
    }

    private static Long optionalInteger(JsonNode schema, String field) {
        JsonNode node = schema.get(field);
        if (node == null) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw violation(field + " must be an integer");
        }
        return node.longValue();
    }

    private static void requireDepth(int depth) {
        if (depth > MAX_DEPTH) {
            throw violation("schema nesting depth exceeds " + MAX_DEPTH);
        }
    }

    private static SchemaViolation violation(String message) {
        return new SchemaViolation(message);
    }

    private static final class SchemaViolation extends RuntimeException {
        SchemaViolation(String message) {
            super(message);
        }
    }
}
