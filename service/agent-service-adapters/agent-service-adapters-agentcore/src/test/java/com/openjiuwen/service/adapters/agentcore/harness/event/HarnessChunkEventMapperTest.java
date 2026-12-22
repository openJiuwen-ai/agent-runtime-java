/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.service.spec.dto.QueryChunk;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the mapping of execution results to the visible gateway events, and the accumulated text and tool
 * events that the protocol layer persists.
 */
class HarnessChunkEventMapperTest {

    private static final String SESSION = "session-1";

    @Test
    void textChunksBecomeDeltaEventsAndAccumulate() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();

        List<Map<String, Object>> first = mapper.visibleEvents(new QueryChunk("chunk", "Hello"));
        List<Map<String, Object>> second = mapper.visibleEvents(new QueryChunk("chunk", ", world"));

        assertThat(first).hasSize(1);
        assertThat(first.get(0)).containsEntry("event_type", "chat.delta").containsEntry("content", "Hello");
        assertThat(second.get(0)).containsEntry("content", ", world");
        assertThat(mapper.text()).isEqualTo("Hello, world");
    }

    @Test
    void textIsExtractedFromNestedPayloadMaps() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("payload", Map.of("content", "nested"));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("content", "nested");
    }

    @Test
    void reasoningChunksBecomeReasoningEventsAndStayPendingUntilAToolCall() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> data = Map.of("type", "llm_reasoning", "payload", Map.of("content", "thinking"));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("event_type", "chat.reasoning").containsEntry("content", "thinking");
        assertThat(mapper.pendingReasoning()).isEqualTo("thinking");
        assertThat(mapper.reasoning()).isEqualTo("thinking");
        assertThat(mapper.reasoningUpdatedAt()).isPositive();
    }

    @Test
    void aCompleteToolCallIsEmittedOnceAndCarriesPendingReasoning() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk",
                Map.of("type", "llm_reasoning", "payload", Map.of("content", "thinking"))));
        Map<String, Object> data = railToolCall("call-1", "read_file", "{\"path\":\"a.txt\"}");

        List<Map<String, Object>> first = mapper.visibleEvents(new QueryChunk("chunk", data));
        List<Map<String, Object>> second = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(first).hasSize(1);
        Map<String, Object> event = first.get(0);
        assertThat(event).containsEntry("event_type", "chat.tool_call")
                .containsEntry("tool_name", "read_file")
                .containsEntry("tool_call_id", "call-1")
                .containsEntry("reasoning_content", "thinking");
        assertThat(second).isEmpty();
        assertThat(mapper.pendingReasoning()).isEmpty();
    }

    /** The rail writes {@code {"type":"tool_call","tool_call":{name,arguments,tool_call_id,display_name}}}. */
    private static Map<String, Object> railToolCall(String id, String name, String arguments) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("name", name);
        call.put("arguments", arguments);
        call.put("tool_call_id", id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("type", "tool_call");
        data.put("tool_call", call);
        return data;
    }

    @Test
    void aToolCallWithIncompleteArgumentsIsNotEmitted() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("id", "call-2");
        part.put("function", Map.of("name", "bash", "arguments", "{\"command\":\"ec"));
        Map<String, Object> data = Map.of("payload", Map.of("tool_calls", List.of(part)));

        assertThat(mapper.visibleEvents(new QueryChunk("chunk", data))).isEmpty();
    }

    @Test
    void aToolCallWithSensitiveArgumentsIsSanitized() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        ToolCall call = new ToolCall();
        call.setId("call-3");
        call.setName("bash");
        call.setArguments("{\"command\":\"token=abc123\"}");
        Map<String, Object> data = Map.of("payload", Map.of("tool_calls", List.of(call)));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(events).hasSize(1);
        assertThat(events.get(0).get("tool_call").toString()).doesNotContain("abc123").contains("******");
    }

    @Test
    void toolResultsAreEmittedOnceAndCloseTheCall() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", "tool_output");
        result.put("payload", Map.of("tool_call_id", "call-1", "tool_name", "read_file", "raw_output", "line"));

        List<Map<String, Object>> first = mapper.visibleEvents(new QueryChunk("chunk", result));
        List<Map<String, Object>> second = mapper.visibleEvents(new QueryChunk("chunk", result));

        assertThat(first).hasSize(1);
        assertThat(first.get(0)).containsEntry("event_type", "chat.tool_result")
                .containsEntry("tool_call_id", "call-1")
                .containsEntry("result", "line")
                .containsEntry("success", true);
        assertThat(second).isEmpty();
    }

    @Test
    void aFailedToolResultIsReportedAsUnsuccessful() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> result = Map.of("type", "tool_result",
                "payload", Map.of("tool_call_id", "call-1", "tool_name", "bash", "is_error", true, "result", "boom"));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", result));

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("success", false);
    }

    @Test
    void toolUpdatesArePassedThroughWithTheirEventType() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> update = Map.of("type", "tool_update",
                "payload", Map.of("tool_call_id", "call-1", "status", "running"));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", update));

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("event_type", "chat.tool_update").containsEntry("status", "running");
    }

    @Test
    void interruptAndErrorChunksProduceNoVisibleEvents() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();

        assertThat(mapper.visibleEvents(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of("a", 1)))).isEmpty();
        assertThat(mapper.visibleEvents(new QueryChunk(QueryChunk.TYPE_ERROR, "boom"))).isEmpty();
        assertThat(mapper.visibleEvents(null)).isEmpty();
    }

    @Test
    void aSendFileResultAlsoProducesAFileEventBoundToTheDeliverySession() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(0, "demo", SESSION);
        Map<String, Object> prepared = Map.of("success", true, "files",
                List.of(Map.of("path", "/w/out/report.pdf", "name", "report.pdf", "size", 10, "mime_type",
                        "application/pdf")));
        Map<String, Object> result = Map.of("type", "tool_output", "payload",
                Map.of("tool_call_id", "call-1", "tool_name", "send_file_to_user", "raw_output", prepared));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", result));

        assertThat(events).hasSize(2);
        assertThat(events.get(1)).containsEntry("event_type", "chat.file");
        List<?> files = (List<?>) events.get(1).get("files");
        assertThat(files).hasSize(1);
        assertThat(((Map<?, ?>) files.get(0)).get("download_url").toString())
                .isEqualTo("/file-api/download?session_id=session-1&path=%2Fw%2Fout%2Freport.pdf");
    }

    @Test
    void aSendFileResultWithoutADeliverySessionProducesNoFileEvent() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        Map<String, Object> prepared = Map.of("success", true,
                "files", List.of(Map.of("path", "/w/report.pdf", "name", "report.pdf")));
        Map<String, Object> result = Map.of("type", "tool_output", "payload",
                Map.of("tool_call_id", "call-1", "tool_name", "send_file_to_user", "raw_output", prepared));

        assertThat(mapper.visibleEvents(new QueryChunk("chunk", result))).hasSize(1);
    }

    @Test
    void providerUsageBecomesAContextUsageEventOnce() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(100_000, "demo");
        UsageMetadata usage = new UsageMetadata();
        usage.setInputTokens(1200);
        usage.setModelName("demo");
        Map<String, Object> data = Map.of("type", "llm_usage", "payload", Map.of("usage_metadata", usage));

        List<Map<String, Object>> first = mapper.visibleEvents(new QueryChunk("chunk", data));
        List<Map<String, Object>> second = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(first).hasSize(1);
        assertThat(first.get(0)).containsEntry("event_type", "context.usage")
                .containsEntry("tokens_used", 1200)
                .containsEntry("context_max", 100_000)
                .containsEntry("source", "provider")
                .containsEntry("model", "demo");
        assertThat(second).isEmpty();
    }

    @Test
    void usageWithoutAnInputTokenCountFallsBackToTheTotalTokenCount() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(100_000, "demo");
        UsageMetadata usage = new UsageMetadata();
        usage.setTotalTokens(900);
        Map<String, Object> data = Map.of("type", "llm_usage", "payload", Map.of("usage_metadata", usage));

        List<Map<String, Object>> events = mapper.visibleEvents(new QueryChunk("chunk", data));

        assertThat(events).hasSize(1);
        assertThat(events.get(0)).containsEntry("tokens_used", 900);
    }

    @Test
    void usageWithoutAnyTokenCountProducesNoEventAndDoesNotFail() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(100_000, "demo");
        Map<String, Object> data = Map.of("type", "llm_usage", "payload",
                Map.of("usage_metadata", new UsageMetadata()));

        assertThat(mapper.visibleEvents(new QueryChunk("chunk", data))).isEmpty();
    }

    @Test
    void theLocalEstimateIsEmittedOnlyWhenNoProviderUsageArrived() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper(100_000, "demo");
        mapper.setEstimatedTokens(800);

        assertThat(mapper.fallbackUsageEvent()).isPresent()
                .get().extracting(event -> event.get("source")).isEqualTo("local_estimate");
        assertThat(mapper.fallbackUsageEvent()).isEmpty();

        HarnessChunkEventMapper withProviderUsage = new HarnessChunkEventMapper(100_000, "demo");
        withProviderUsage.setEstimatedTokens(800);
        UsageMetadata usage = new UsageMetadata();
        usage.setInputTokens(1200);
        withProviderUsage.visibleEvents(new QueryChunk("chunk",
                Map.of("type", "llm_usage", "payload", Map.of("usage_metadata", usage))));

        assertThat(withProviderUsage.fallbackUsageEvent()).isEmpty();
    }

    @Test
    void finalEventCarriesTheTextAndTheCancellationFlag() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk", "Hello"));

        assertThat(mapper.finalEvent(false)).containsEntry("event_type", "chat.final")
                .containsEntry("content", "Hello")
                .containsEntry("is_complete", true)
                .doesNotContainKey("cancelled");
        assertThat(mapper.finalEvent(true)).containsEntry("cancelled", true);
    }

    @Test
    void errorEventSanitizesTheMessageAndKeepsTheTextSoFar() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk", "Hello"));

        Map<String, Object> event = mapper.errorEvent("AGENT_STREAM_ERROR", "upstream rejected token=abc123");

        assertThat(event).containsEntry("event_type", "chat.error")
                .containsEntry("code", "AGENT_STREAM_ERROR")
                .containsEntry("content", "Hello");
        assertThat(event.get("error").toString()).doesNotContain("abc123");
        assertThat(mapper.errorEvent(null, null)).containsEntry("code", "AGENT_STREAM_ERROR")
                .containsEntry("error", "Agent stream failed");
    }

    @Test
    void closePendingToolsEndsEveryCallWithoutAResult() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk", Map.of("payload", Map.of("tool_calls",
                List.of(mapCall("call-1", "read_file"), mapCall("call-2", "bash"))))));
        mapper.visibleEvents(new QueryChunk("chunk", Map.of("type", "tool_output",
                "payload", Map.of("tool_call_id", "call-1", "tool_name", "read_file", "raw_output", "ok"))));

        List<Map<String, Object>> closed = mapper.closePendingTools(true);

        assertThat(closed).hasSize(1);
        assertThat(closed.get(0)).containsEntry("tool_call_id", "call-2")
                .containsEntry("event_type", "chat.tool_result")
                .containsEntry("cancelled", true);
        assertThat(closed.get(0).get("raw_output").toString()).contains("TOOL_CANCELLED");
        assertThat(mapper.closePendingTools(true)).isEmpty();
    }

    @Test
    void toolEventsAreRecordedInEmissionOrderAndReturnedAsCopies() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk", Map.of("payload", Map.of("tool_calls",
                List.of(mapCall("call-1", "read_file"))))));
        mapper.visibleEvents(new QueryChunk("chunk", Map.of("type", "tool_output",
                "payload", Map.of("tool_call_id", "call-1", "tool_name", "read_file", "raw_output", "ok"))));

        List<Map<String, Object>> toolEvents = mapper.toolEvents();

        assertThat(toolEvents).hasSize(2);
        assertThat(toolEvents.get(0)).containsEntry("event_type", "chat.tool_call");
        assertThat(toolEvents.get(1)).containsEntry("event_type", "chat.tool_result");
        assertThat(toolEvents.get(0)).isUnmodifiable();
    }

    @Test
    void anAnswerChunkArrivingAfterTextIsNotEmittedAgain() {
        HarnessChunkEventMapper mapper = new HarnessChunkEventMapper();
        mapper.visibleEvents(new QueryChunk("chunk", "Hello"));

        assertThat(mapper.visibleEvents(new QueryChunk("chunk",
                Map.of("type", "answer", "content", "Hello")))).isEmpty();
    }

    private static Map<String, Object> mapCall(String id, String name) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("id", id);
        call.put("function", Map.of("name", name, "arguments", "{}"));
        return call;
    }
}
