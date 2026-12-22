package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** Strict allowlist deserializer for conversation PATCH requests. */
public final class UpdateConversationRequestDeserializer extends StdDeserializer<UpdateConversationRequest> {
    public UpdateConversationRequestDeserializer() {
        super(UpdateConversationRequest.class);
    }

    @Override
    public UpdateConversationRequest deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        if (!parser.isExpectedStartObjectToken()) {
            throw JsonMappingException.from(parser, "conversation update body must be a JSON object");
        }
        boolean titlePresent = false;
        String title = null;
        boolean statusPresent = false;
        String status = null;
        Set<String> seen = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME || !seen.add(parser.currentName())) {
                throw JsonMappingException.from(parser, "conversation update fields must be unique");
            }
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            if ("title".equals(field)) {
                titlePresent = true;
                if (token == JsonToken.VALUE_STRING) {
                    title = parser.getText();
                } else {
                    throw JsonMappingException.from(parser, "title must be a non-null string");
                }
            } else if ("status".equals(field)) {
                statusPresent = true;
                if (token == JsonToken.VALUE_STRING) {
                    status = parser.getText();
                } else {
                    throw JsonMappingException.from(parser, "status must be a non-null string");
                }
            } else {
                throw JsonMappingException.from(parser, "conversation update field is unsupported");
            }
        }
        if (parser.nextToken() != null) {
            throw JsonMappingException.from(parser, "conversation update body must contain exactly one JSON object");
        }
        return new UpdateConversationRequest(titlePresent, title, statusPresent, status);
    }
}
