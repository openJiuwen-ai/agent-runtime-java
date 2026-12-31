/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.http;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.e2a.wire.E2AJson;
import com.openjiuwen.service.e2a.wire.E2AResponse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the HTTP envelope shapes the gateway reads.
 *
 * @since 2026-12-18
 */
class HttpFramesTest {
    @Nested
    @DisplayName("SSE records")
    class Sse {
        @Test
        void pushReady_noArgs_isGatewayPushReadyEvent() {
            // Given / When
            String frame = HttpFrames.pushReady();

            // Then: the bare JSON record. SseEmitter writes the "data:" prefix itself; a prefix here would
            // reach the gateway as "data:data:" and a standard SSE parser would hand back a literal "data: ...".
            assertThat(frame).isEqualTo("{\"event_type\":\"gateway.push_ready\"}");
        }

        @Test
        void sse_chunkFrame_hasSixFieldsAndPayloadIsEvent() {
            // Given
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.tool_call");
            event.put("tool", "read_file");
            E2AResponse chunk = E2AResponse.chunk("r1", event, "web", 2);

            // When
            Map<String, Object> record = E2AJson.readMap(HttpFrames.sseData(chunk));

            // Then
            assertThat(record).containsOnlyKeys("request_id", "channel_id", "payload", "is_complete", "metadata",
                    "sequence");
            assertThat(record).containsEntry("request_id", "r1").containsEntry("channel_id", "web")
                    .containsEntry("is_complete", false).containsEntry("sequence", 2);
            assertThat(record.get("payload")).isEqualTo(event);
        }

        @Test
        void sse_finalFrame_payloadIsClosingEventAndComplete() {
            // Given
            Map<String, Object> closing = Map.of("event_type", "chat.final", "is_complete", true);
            E2AResponse complete = E2AResponse.complete("r1", closing, "web", true, 1);

            // When
            Map<String, Object> record = E2AJson.readMap(HttpFrames.sseData(complete));

            // Then
            assertThat(record).containsEntry("is_complete", true);
            assertThat(record.get("payload")).isEqualTo(closing);
        }

        @Test
        void sse_textDelta_payloadIsTheChatDeltaEvent() {
            // Given
            E2AResponse chunk = E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "hi",
                    "source_chunk_type", "llm_output", "session_id", "s1"), "web", 0);

            // When
            Map<String, Object> record = E2AJson.readMap(HttpFrames.sseData(chunk));

            // Then: the gateway dispatches the payload by event_type and reads its text from content.
            assertThat(record.get("payload")).isEqualTo(Map.of("event_type", "chat.delta", "content", "hi",
                    "source_chunk_type", "llm_output", "session_id", "s1"));
        }

        @Test
        void sse_any_isSingleLine() {
            // Given
            E2AResponse chunk = E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "a\nb"), "web",
                    0);

            // When
            String frame = HttpFrames.sse(chunk);

            // Then
            assertThat(frame).startsWith("data: ").endsWith("\n\n");
            assertThat(frame.substring(6, frame.length() - 2)).doesNotContain("\n");
        }
    }

    @Nested
    @DisplayName("unary channel")
    class Channel {
        @Test
        void send_intermediateThenTerminal_returnsTerminal() {
            // Given
            UnaryChannel channel = new UnaryChannel();
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "part"), "web", 0));

            // When
            channel.send(E2AResponse.complete("r1", Map.of("event_type", "chat.final"), "web", true, 1));

            // Then
            assertThat(channel.response().isFinalFrame()).isTrue();
            assertThat(channel.response().body().get("result")).isEqualTo(Map.of("event_type", "chat.final"));
        }

        /**
         * A chat ends with its status; the answer is the event before it.
         */
        @Test
        void send_chatEndsWithItsStatus_returnsTheAnswer() {
            // Given
            UnaryChannel channel = new UnaryChannel();
            Map<String, Object> answer = Map.of("event_type", "chat.final", "content", "text");
            channel.send(E2AResponse.chunk("r1", answer, "web", 0));

            // When
            channel.send(E2AResponse.complete("r1", Map.of("event_type", "chat.processing_status",
                    "is_processing", false), "web", true, 1));

            // Then
            assertThat(channel.response().isFinalFrame()).isTrue();
            assertThat(channel.response().body().get("result")).isEqualTo(answer);
        }

        @Test
        void send_noTerminalFlag_returnsLastFrame() {
            // Given
            UnaryChannel channel = new UnaryChannel();

            // When
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "a"), "web", 0));
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "b"), "web", 1));

            // Then
            assertThat(channel.response().sequence()).isEqualTo(1);
        }

        @Test
        void response_nothingWritten_returnsNull() {
            // Given / When / Then
            assertThat(new UnaryChannel().response()).isNull();
        }

        @Test
        void send_recordFramesWithCollectionOn_mergedIntoTerminalResult() {
            // Given: a handler streams two history records and then the closing frame
            UnaryChannel channel = new UnaryChannel(true);

            // When
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "history.message", "content", "first"),
                    "web", 0));
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "history.message", "content", "second"),
                    "web", 1));
            channel.send(E2AResponse.complete("r1", Map.of("status", "done"), "web", true, 2));

            // Then: the records travel with the closing frame, whose own fields are kept
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) channel.response().body().get("result");
            assertThat(result).containsEntry("status", "done");
            assertThat(result.get("messages")).isEqualTo(List.of(
                    Map.of("event_type", "history.message", "content", "first"),
                    Map.of("event_type", "history.message", "content", "second")));
        }

        @Test
        void send_recordFramesWithCollectionOff_areNotCollected() {
            // Given: a chat handler streams text and then the closing frame; collection is off by default
            UnaryChannel channel = new UnaryChannel();

            // When
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "part"), "web", 0));
            channel.send(E2AResponse.complete("r1", Map.of("event_type", "chat.final"), "web", true, 1));

            // Then: partial output never ends up in the answer
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) channel.response().body().get("result");
            assertThat(result).isEqualTo(Map.of("event_type", "chat.final"));
        }

        @Test
        void send_chatErrorThenClosing_answersAFailureNotAnEmptySuccess() {
            // Given: the handler ends a failed chat the same way on every ingress, with the error event then
            // the closing frame
            UnaryChannel channel = new UnaryChannel();

            // When
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.delta", "content", "part"), "web", 0));
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.error", "code", "AGENT_STREAM_ERROR",
                    "error", "model is down"), "web", 1));
            channel.send(E2AResponse.complete("r1", Map.of("event_type", "chat.final", "is_complete", true), "web",
                    true, 2));

            // Then: the answer is the failure, with the event's code and text; the closing frame alone would
            // have answered an empty success
            E2AResponse answer = channel.response();
            assertThat(answer.responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            assertThat(answer.isFinalFrame()).isTrue();
            assertThat(answer.requestId()).isEqualTo("r1");
            assertThat(answer.channel()).isEqualTo("web");
            assertThat(answer.body().get(E2AResponse.BODY_DETAILS)).isEqualTo(Map.of("code", "AGENT_STREAM_ERROR",
                    "error", "model is down"));
        }

        @Test
        void send_chatErrorWithHttpFrames_okIsFalseAndCodeIsTheEventCode() {
            // Given
            UnaryChannel channel = new UnaryChannel();
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.error", "code", "AGENT_STREAM_ERROR",
                    "error", "model is down"), "web", 0));
            channel.send(E2AResponse.complete("r1", Map.of("event_type", "chat.final"), "web", true, 1));

            // When: the body the gateway's HTTP client reads
            Map<String, Object> body = HttpFrames.failure(channel.response());

            // Then
            assertThat(body).containsEntry("ok", false);
            @SuppressWarnings("unchecked")
            Map<String, Object> error = (Map<String, Object>) body.get("error");
            assertThat(error).containsEntry("code", "AGENT_STREAM_ERROR").containsEntry("message", "model is down");
        }

        @Test
        void send_chatErrorWithoutClosingFrame_stillAnswersTheFailure() {
            // Given: the error event arrived, but the handler never wrote the closing frame
            UnaryChannel channel = new UnaryChannel();
            channel.send(E2AResponse.chunk("r1", Map.of("event_type", "chat.error", "error", "model is down"), "web",
                    0));

            // When / Then: the failure is answered, with the stream error code the event did not carry
            E2AResponse answer = channel.response();
            assertThat(answer.responseKind()).isEqualTo(E2AConstants.KIND_ERROR);
            assertThat(answer.requestId()).isEqualTo("r1");
            assertThat(answer.body().get(E2AResponse.BODY_DETAILS)).isEqualTo(Map.of(
                    "code", E2AConstants.CODE_AGENT_STREAM_ERROR, "error", "model is down"));
        }
    }

    @Nested
    @DisplayName("unary bodies")
    class Unary {
        @Test
        void ok_successFrame_hasOkTrueAndBareData() {
            // Given
            Map<String, Object> result = Map.of("session_id", "s1", "title", "t");
            E2AResponse frame = E2AResponse.complete("r1", result, "web");

            // When
            Map<String, Object> body = HttpFrames.ok(frame);

            // Then
            assertThat(body).containsEntry("request_id", "r1").containsEntry("ok", true).containsEntry("data", result)
                    .containsKey("metadata").doesNotContainKey("error");
        }

        @Test
        void failure_errorFrame_hasOkFalseAndErrorWithBusinessCode() {
            // Given
            E2AResponse frame = E2AResponse.error("r1", "SESSION_NOT_FOUND", "gone", "web");

            // When
            Map<String, Object> body = HttpFrames.failure(frame);

            // Then: the gateway's HTTP client reads error.code first, so the business code must be there and
            // not only inside details (where the E2A frame puts it).
            assertThat(body).containsEntry("request_id", "r1").containsEntry("ok", false);
            @SuppressWarnings("unchecked")
            Map<String, Object> error = (Map<String, Object>) body.get("error");
            assertThat(error).containsEntry("code", "SESSION_NOT_FOUND").containsEntry("message", "gone");
            @SuppressWarnings("unchecked")
            Map<String, Object> details = (Map<String, Object>) error.get("details");
            assertThat(details).containsEntry("code", "SESSION_NOT_FOUND").containsEntry("error", "gone");
        }

        @Test
        void invalidJson_any_hasInvalidJsonCode() {
            // Given / When
            Map<String, Object> body = HttpFrames.invalidJson("Unexpected token");

            // Then
            assertThat(body).containsEntry("ok", false);
            assertThat(body.get("error")).isNotNull();
        }
    }
}
