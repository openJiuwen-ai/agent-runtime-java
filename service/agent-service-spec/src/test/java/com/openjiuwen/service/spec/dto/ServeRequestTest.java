/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests message selection and message-scoped metadata access.
 *
 * @since 0.1.0
 */
class ServeRequestTest {

    @Test
    void inputTurnContext_isExcludedFromJsonAndDebugOutput() throws Exception {
        var mapper = new ObjectMapper();
        var request = mapper.readValue("{\"conversationId\":\"s\",\"inputTurnContext\":\"body\"}",
                ServeRequest.class);
        assertThat(request.getInputTurnContext()).isNull();

        request.setInputTurnContext("internal-identity");
        assertThat(mapper.writeValueAsString(request))
                .doesNotContain("inputTurnContext", "internal-identity");
        assertThat(request.toString()).doesNotContain("internal-identity");
    }

    @Test
    void returnsMetadataFromSameLatestUserMessageAsQuery() {
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(message("user", "first", Map.of("trace", "old")),
                message("assistant", "middle", Map.of("trace", "agent")),
                message("user", "latest", Map.of("trace", "current"))));

        assertThat(request.lastUserQuery()).isEqualTo("latest");
        assertThat(request.lastUserMessageMetadata()).containsExactlyEntriesOf(Map.of("trace", "current"));
    }

    @Test
    void returnsDefensiveMetadataCopyAndEmptyMapWhenAbsent() {
        Map<String, Object> sourceMetadata = new LinkedHashMap<>();
        sourceMetadata.put("trace", "original");
        Map<String, Object> sourceMessage = message("user", "hello", sourceMetadata);
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(sourceMessage));

        Map<String, Object> extracted = request.lastUserMessageMetadata();
        extracted.put("trace", "changed");

        assertThat(sourceMetadata).containsEntry("trace", "original");
        sourceMessage.remove("metadata");
        assertThat(request.lastUserMessageMetadata()).isEmpty();
    }

    @Test
    void returnsPartsFromSameLatestUserMessageAsQuery() {
        Map<String, Object> latest = message("user", "latest", Map.of());
        latest.put("parts", List.of(Map.of("kind", "text", "text", "latest")));
        Map<String, Object> first = message("user", "first", Map.of());
        first.put("parts", List.of(Map.of("kind", "text", "text", "first")));
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(first, message("assistant", "middle", Map.of()), latest));

        assertThat(request.lastUserQuery()).isEqualTo("latest");
        assertThat(request.lastUserParts()).extracting(part -> part.get("text")).containsExactly("latest");
    }

    @Test
    void lastUserPartsReturnsEmptyListWhenAbsent() {
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(message("user", "hello", Map.of())));

        assertThat(request.lastUserParts()).isEmpty();
    }

    @Test
    void lastUserPartsSupportsMessageWithoutContent() {
        Map<String, Object> latest = message("user", null, Map.of());
        latest.put("parts", List.of(Map.of("kind", "raw", "bytesBase64", "aW1hZ2U=")));
        Map<String, Object> older = message("user", "older", Map.of());
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(older, latest));

        assertThat(request.lastUserQuery()).isEmpty();
        assertThat(request.lastUserParts()).hasSize(1);
        assertThat(request.lastUserParts().get(0))
                .containsEntry("kind", "raw")
                .containsEntry("bytesBase64", "aW1hZ2U=");
    }

    private static Map<String, Object> message(String role, String content, Map<String, Object> metadata) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        message.put("metadata", metadata);
        return message;
    }
}
