/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.wire.E2AEnvelope;
import com.openjiuwen.service.spec.dto.ServeRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the request context and the conversion to the orchestrator's request.
 *
 * @since 2026-12-18
 */
class E2ARequestContextTest {

    private static E2AEnvelope envelope(String method, Map<String, Object> params, String userId) {
        return new E2AEnvelope(null, "r1", "s1", "web", userId, method, params, true, null, null, null, null);
    }

    @Nested
    @DisplayName("request context")
    class Context {

        @Test
        void fromEnvelope_missingUser_becomesAnonymous() {
            // Given
            E2AEnvelope envelope = envelope("session.list", Map.of(), null);

            // When
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope);

            // Then
            assertThat(context.userId()).isEqualTo(E2ARequestContext.ANONYMOUS_USER);
            assertThat(context.method()).isEqualTo("session.list");
        }

        @Test
        void fromEnvelope_routingKeys_copiedIntoMetadata() {
            // Given
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("mode", "agent");
            params.put("model_name", "gpt");
            params.put("query", "hello");

            // When
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope("chat.send", params, "u1"));

            // Then
            assertThat(context.metadata()).containsEntry("request_id", "r1").containsEntry("channel_id", "web")
                    .containsEntry("mode", "agent").containsEntry("model_name", "gpt").doesNotContainKey("query");
        }

        @Test
        void constructor_nullCollections_replacedByEmpty() {
            // Given / When
            E2ARequestContext context = new E2ARequestContext("session.list", null, null, "r1", "u1", null, false,
                    null);

            // Then
            assertThat(context.params()).isEmpty();
            assertThat(context.metadata()).isEmpty();
        }
    }

    @Nested
    @DisplayName("conversion to serve request")
    class Serve {

        @Test
        void toServeRequest_queryText_becomesUserMessage() {
            // Given
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("query", "hello");
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope("chat.send", params, "u1"));

            // When
            ServeRequest serve = E2AServeBridge.toServeRequest(context);

            // Then
            assertThat(serve.getConversationId()).isEqualTo("s1");
            assertThat(serve.getUserId()).isEqualTo("u1");
            assertThat(serve.getTenantId()).isEqualTo("u1");
            assertThat(serve.isStream()).isTrue();
            assertThat(serve.getMessages()).hasSize(1);
            assertThat(serve.getMessages().get(0)).containsEntry("role", "user").containsEntry("content", "hello");
        }

        @Test
        void toServeRequest_messageList_keptVerbatim() {
            // Given
            List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", "first"),
                    Map.of("role", "assistant", "content", "reply"));
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("messages", messages);
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope("chat.send", params, "u1"));

            // When
            ServeRequest serve = E2AServeBridge.toServeRequest(context);

            // Then
            assertThat(serve.getMessages()).hasSize(2);
            assertThat(serve.getMessages().get(1)).containsEntry("role", "assistant");
        }

        @Test
        void toServeRequest_noQuery_providesEmptyUserMessage() {
            // Given
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope("chat.send", Map.of(), "u1"));

            // When
            ServeRequest serve = E2AServeBridge.toServeRequest(context);

            // Then
            assertThat(serve.getMessages()).hasSize(1);
            assertThat(serve.getMessages().get(0)).containsEntry("content", "");
        }

        @Test
        void toServeRequest_contentFallback_usedWhenQueryAbsent() {
            // Given
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("content", "fallback text");
            E2ARequestContext context = E2ARequestContext.fromEnvelope(envelope("chat.send", params, "u1"));

            // When
            ServeRequest serve = E2AServeBridge.toServeRequest(context);

            // Then
            assertThat(serve.getMessages().get(0)).containsEntry("content", "fallback text");
        }
    }

    @Nested
    @DisplayName("chunk text extraction")
    class Text {

        @Test
        void extract_stringData_returnedVerbatim() {
            // Given / When / Then
            assertThat(ChunkText.extract("plain")).isEqualTo("plain");
        }

        @Test
        void extract_toolChunk_returnsEmpty() {
            // Given
            Map<String, Object> chunk = Map.of("type", "tool_call", "content", "ignored");

            // When / Then
            assertThat(ChunkText.extract(chunk)).isEmpty();
        }

        @Test
        void extract_nestedPayload_readsNestedText() {
            // Given
            Map<String, Object> chunk = Map.of("payload", Map.of("text", "nested"));

            // When / Then
            assertThat(ChunkText.extract(chunk)).isEqualTo("nested");
        }

        @Test
        void extract_outputEnvelope_unwrapsOutput() {
            // Given
            Map<String, Object> chunk = Map.of("output", Map.of("output", "deep"));

            // When / Then
            assertThat(ChunkText.extract(chunk)).isEqualTo("deep");
        }

        @Test
        void extract_directContent_preferredOverNested() {
            // Given
            Map<String, Object> chunk = Map.of("content", "direct", "payload", Map.of("text", "nested"));

            // When / Then
            assertThat(ChunkText.extract(chunk)).isEqualTo("direct");
        }
    }

    @Test
    void fail_businessCode_exposesCodeAndMessage() {
        // Given / When
        HandlerResult result = HandlerResult.fail("SESSION_NOT_FOUND", "gone");

        // Then
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo("SESSION_NOT_FOUND");
        assertThat(result.getMessage()).isEqualTo("gone");
    }
}
