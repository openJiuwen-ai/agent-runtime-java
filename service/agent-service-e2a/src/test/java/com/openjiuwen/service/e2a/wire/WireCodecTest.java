/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.wire;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the wire shapes against the gateway's contract.
 *
 * @since 2026-12-18
 */
class WireCodecTest {
    @Nested
    @DisplayName("connection.ack handshake frame")
    class ConnectionAck {
        @Test
        void encodeConnectionAck_noArgs_carriesReadinessPayload() {
            // Given
            Map<String, Object> frame;

            // When
            frame = E2AJson.readMap(WireCodec.encodeConnectionAck());

            // Then
            assertThat(frame).containsEntry("type", "event").containsEntry("event", "connection.ack");
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) frame.get("payload");
            assertThat(payload).containsEntry("status", "ready").containsEntry("readiness", "AGENT_READY");
        }
    }

    @Nested
    @DisplayName("request envelope decoding")
    class Envelope {
        @Test
        void decodeEnvelope_compatibilityKeys_readsCanonicalField() {
            // Given
            String json = "{\"request_id\":\"r1\",\"channel_id\":\"web\",\"req_method\":\"session.list\","
                    + "\"is_stream\":true}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then
            assertThat(envelope.channel()).isEqualTo("web");
            assertThat(envelope.method()).isEqualTo("session.list");
            assertThat(envelope.isStream()).isTrue();
            assertThat(envelope.protocolVersion()).isEqualTo(E2AConstants.PROTOCOL_VERSION);
        }

        @Test
        void decodeEnvelope_legacyMetadataAndBinding_mergesIntoContext() {
            // Given
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\",\"metadata\":{\"trace\":\"t\"},"
                    + "\"binding\":\"b1\"}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then
            assertThat(envelope.channelContext()).containsEntry("trace", "t");
            assertThat(envelope.provenance()).containsEntry("migrated_from_binding", "b1");
        }

        @Test
        void decodeEnvelope_bindingWrappedInValue_readsTheValue() {
            // Given: the legacy field may arrive as an object with the value under "value"
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\",\"binding\":{\"value\":\"acp\"}}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then: the value is kept, not the rendered object
            assertThat(envelope.provenance()).containsEntry("migrated_from_binding", "acp");
        }

        @Test
        void decodeEnvelope_bindingFromAcp_correctsSourceProtocol() {
            // Given
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\","
                    + "\"provenance\":{\"source_protocol\":\"e2a\"},\"binding\":\"acp\"}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then: the request was written for ACP, so the recorded protocol says so
            assertThat(envelope.provenance()).containsEntry("source_protocol", E2AConstants.SOURCE_PROTOCOL_ACP);
        }

        @Test
        void decodeEnvelope_bindingInternal_keepsSourceProtocol() {
            // Given
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\","
                    + "\"provenance\":{\"source_protocol\":\"e2a\"},\"binding\":\"internal\"}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then: an internal binding is not another protocol
            assertThat(envelope.provenance()).containsEntry("source_protocol", E2AConstants.SOURCE_PROTOCOL_E2A)
                    .containsEntry("migrated_from_binding", "internal");
        }

        @Test
        void decodeEnvelope_provenanceAlreadyMigrated_leavesItAlone() {
            // Given
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\","
                    + "\"provenance\":{\"source_protocol\":\"a2a\",\"migrated_from_binding\":\"a2a\"},"
                    + "\"binding\":\"acp\"}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then: a provenance that already carries the migrated value is not migrated twice
            assertThat(envelope.provenance()).containsEntry("source_protocol", "a2a")
                    .containsEntry("migrated_from_binding", "a2a");
        }

        @Test
        void decodeEnvelope_payloadObject_mergesIntoParams() {
            // Given
            String json = "{\"request_id\":\"r1\",\"method\":\"chat.send\",\"params\":{\"query\":\"a\"},"
                    + "\"payload\":{\"session_id\":\"s1\"}}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then
            assertThat(envelope.params()).containsEntry("query", "a").containsEntry("session_id", "s1");
        }

        @Test
        void decodeEnvelope_notJson_throwsIllegalArgument() {
            // Given
            String json = "not json";

            // When / Then
            assertThatThrownBy(() -> WireCodec.decodeEnvelope(json)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("response frame encoding")
    class Response {
        @Test
        void complete_result_putsResultInBodyAndOmitsNulls() {
            // Given
            E2AResponse response;

            // When
            response = E2AResponse.complete("r1", Map.of("session_id", "s1"), "web");

            // Then
            Map<String, Object> wire = response.toMap();
            assertThat(wire).containsEntry("response_kind", "e2a.complete").containsEntry("status", "succeeded")
                    .containsEntry("is_final", true).containsEntry("sequence", 0)
                    .containsEntry("identity_origin", "agent");
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) wire.get("body");
            assertThat(body).containsKey("result");
        }

        @Test
        void chunk_chatDelta_flattensToTextKindAndLiftsIdentity() {
            // Given
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.delta");
            event.put("content", "hel");
            event.put("source_chunk_type", "llm_text");
            event.put("rid", "round-1");
            event.put("member_name", "alpha");

            // When
            E2AResponse response = E2AResponse.chunk("r1", event, "web", 3);

            // Then
            assertThat(response.body()).containsEntry("delta_kind", "text").containsEntry("delta", "hel")
                    .containsEntry("event_type", "chat.delta").containsEntry("source_chunk_type", "llm_text")
                    .containsEntry("rid", "round-1").containsEntry("member_name", "alpha");
            assertThat(response.responseKind()).isEqualTo("e2a.chunk");
            assertThat(response.status()).isEqualTo("in_progress");
            assertThat(response.isFinalFrame()).isFalse();
        }

        @Test
        void chunk_reasoningDelta_flattensToReasoningKind() {
            // Given
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.delta");
            event.put("content", "thinking");
            event.put("source_chunk_type", "llm_reasoning");

            // When
            E2AResponse response = E2AResponse.chunk("r1", event, "web", 0);

            // Then
            assertThat(response.body()).containsEntry("delta_kind", "reasoning").containsEntry("delta", "thinking");
        }

        @Test
        void chunk_otherEvent_keepsCustomKindWithWholeEvent() {
            // Given
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.tool_call");
            event.put("tool", "read_file");

            // When
            E2AResponse response = E2AResponse.chunk("r1", event, "web", 2);

            // Then
            assertThat(response.body()).containsEntry("delta_kind", "custom");
            assertThat(response.body().get("delta")).isEqualTo(event);
        }

        @Test
        void error_businessCode_placesCodeAtBodyDetails() {
            // Given
            E2AResponse response;

            // When
            response = E2AResponse.error("r1", "SESSION_NOT_FOUND", "Session not found", "web");

            // Then
            assertThat(response.responseKind()).isEqualTo("e2a.error");
            assertThat(response.body()).containsEntry("code", "E2A.AGENT_ERROR");
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) response.body().get("details");
            assertThat(details).containsEntry("code", "SESSION_NOT_FOUND").containsEntry("error", "Session not found");
        }

        @Test
        void invalidJson_any_usesInvalidJsonResponseId() {
            // Given
            E2AResponse response;

            // When
            response = E2AResponse.invalidJson("Unexpected character");

            // Then
            assertThat(response.responseId()).isEqualTo("invalid-json");
            assertThat(response.body()).containsEntry("code", "E2A.INVALID_JSON");
        }

        @Test
        void encode_response_keepsSingleLineAndFieldOrder() {
            // Given
            E2AResponse response = E2AResponse.complete("r1", Map.of("ok", true), null);

            // When
            String text = WireCodec.encode(response);

            // Then
            assertThat(text).doesNotContain("\n").startsWith("{\"protocol_version\":\"1.0\",\"response_id\"");
            assertThat(text).doesNotContain("\"channel\"");
        }
    }

    @Nested
    @DisplayName("wire value coercion")
    class Values {
        @Test
        void truthy_pythonSemantics_followsPythonTruthiness() {
            // Given / When / Then
            assertThat(WireValues.truthy("false", true)).isTrue();
            assertThat(WireValues.truthy("", true)).isFalse();
            assertThat(WireValues.truthy(0, true)).isFalse();
            assertThat(WireValues.truthy(null, true)).isTrue();
        }

        @Test
        void timestamp_epochSeconds_formatsIsoUtc() {
            // Given
            Object epoch = 1_700_000_000L;

            // When
            String text = WireValues.timestamp(epoch);

            // Then
            assertThat(text).isEqualTo("2023-11-14T22:13:20Z");
        }

        @Test
        void fromRaw_unknownValue_fallsBackToGiven() {
            // Given / When / Then
            assertThat(IdentityOrigin.fromRaw("agent", IdentityOrigin.USER)).isEqualTo(IdentityOrigin.AGENT);
            assertThat(IdentityOrigin.fromRaw("martian", IdentityOrigin.USER)).isEqualTo(IdentityOrigin.USER);
            assertThat(IdentityOrigin.fromRaw(null, IdentityOrigin.SERVICE)).isEqualTo(IdentityOrigin.SERVICE);
        }

        @Test
        void toMap_emptyOptionalFields_omitsThem() {
            // Given
            E2AEnvelope envelope = new E2AEnvelope(null, null, null, null, null, "session.list", null, false, null,
                    null, null, null);

            // When
            Map<String, Object> wire = envelope.toMap();

            // Then
            assertThat(wire).containsKeys("protocol_version", "method", "params", "is_stream", "identity_origin");
            assertThat(wire).doesNotContainKeys("request_id", "session_id", "channel", "user_id", "timestamp",
                    "provenance", "channel_context");
            assertThat(wire.get("params")).isEqualTo(Map.of());
        }

        @Test
        void fromMap_listParams_keepsListValues() {
            // Given
            String json = "{\"method\":\"chat.send\",\"params\":"
                    + "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}}";

            // When
            E2AEnvelope envelope = WireCodec.decodeEnvelope(json);

            // Then
            assertThat(envelope.params().get("messages")).isEqualTo(List.of(Map.of("role", "user", "content", "hi")));
        }
    }
}
