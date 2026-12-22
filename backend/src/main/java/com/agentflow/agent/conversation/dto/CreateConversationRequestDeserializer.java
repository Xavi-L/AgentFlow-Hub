package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;

/** Strict allowlist deserializer for conversation creation requests. */
public final class CreateConversationRequestDeserializer extends StdDeserializer<CreateConversationRequest> {
    public CreateConversationRequestDeserializer() {
        super(CreateConversationRequest.class);
    }

    @Override
    public CreateConversationRequest deserialize(JsonParser parser, DeserializationContext context)
            throws IOException {
        if (!parser.isExpectedStartObjectToken()) {
            throw JsonMappingException.from(parser, "conversation creation body must be a JSON object");
        }
        String title = null;
        Set<String> seen = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.FIELD_NAME || !seen.add(parser.currentName())) {
                throw JsonMappingException.from(parser, "conversation creation fields must be unique");
            }
            String field = parser.currentName();
            JsonToken token = parser.nextToken();
            if ("title".equals(field)) {
                if (token == JsonToken.VALUE_STRING) {
                    title = parser.getText();
                } else if (token != JsonToken.VALUE_NULL) {
                    throw JsonMappingException.from(parser, "title must be a string");
                }
            } else {
                throw JsonMappingException.from(parser, "conversation creation field is unsupported");
            }
        }
        if (parser.nextToken() != null) {
            throw JsonMappingException.from(parser, "conversation creation body must contain exactly one JSON object");
        }
        return new CreateConversationRequest(title);
    }
}
