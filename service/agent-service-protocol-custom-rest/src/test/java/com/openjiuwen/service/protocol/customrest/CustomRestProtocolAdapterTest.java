/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.customrest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;
import com.openjiuwen.service.spec.engine.GoalStateChange;
import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.InboundRequest;
import com.openjiuwen.service.spec.engine.OutboundFrame;
import com.openjiuwen.service.spec.engine.OutboundResponse;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.ProtocolDecodeException;
import com.openjiuwen.service.spec.engine.RunState;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import reactor.core.publisher.Flux;

/**
 * Unit tests for {@link CustomRestProtocolAdapter}.
 *
 * @since 0.1.6
 */
class CustomRestProtocolAdapterTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private final CustomRestProtocolAdapter adapter = new CustomRestProtocolAdapter(mapper);

    private InboundRequest request(String body) {
        return new InboundRequest("POST", CustomRestProtocolAdapter.ROUTE, Map.of("x-user-id", List.of("user-1")),
                Map.of("project_id", "p1", "agent_id", "travel", "conversation_id", "conv-1"), Map.of(),
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8), "travel",
                new TrustedSubject("tenant-1", "user-1", "default"));
    }

    @Test
    void decode_queryInput_buildsUserMessageWithMetadata() {
        // Given
        InboundRequest request = request("{\"input\":{\"query\":\"book a hotel\"},\"stream\":true}");

        // When
        InboundMessage message = adapter.decode(request);

        // Then
        assertThat(message.text()).isEqualTo("book a hotel");
        assertThat(message.sessionId()).isEqualTo("conv-1");
        assertThat(message.agentId()).isEqualTo("travel");
        assertThat(message.metadata()).containsKeys("body", "headers", "query", "path_variables");
    }

    @Test
    void decode_missingQuery_throws() {
        // Given + When + Then
        assertThatThrownBy(() -> adapter.decode(request("{\"input\":{}}"))).isInstanceOf(ProtocolDecodeException.class);
    }

    @Test
    void controlAddressesExactlyTheNamedGoal() {
        InboundMessage message = adapter.decode(request("""
                {"edp.control":{"action":"cancel"},"goal_id":"goal-2"}
                """));
        assertThat(message.target().goalId()).isEqualTo("goal-2");
        InboundMessage resume = adapter.decode(request("""
                {"edp.control":{"action":"resume"},"goal_id":"goal-2"}
                """));
        assertThat(resume.trigger()).isEqualTo(message.trigger());
        assertThat(resume.text()).isEqualTo("resume");
        assertThatThrownBy(() -> adapter.decode(request("""
                {"edp.control":{"action":"pause"},"goal_id":""}
                """))).isInstanceOf(ProtocolDecodeException.class);
    }

    @Test
    void decode_goalIdInBody_addressesThatGoal() {
        // Given
        InboundRequest request = request("{\"input\":{\"query\":\"yes\"},\"goal_id\":\"goal-9\"}");

        // When
        InboundMessage message = adapter.decode(request);

        // Then
        assertThat(message.target().goalId()).isEqualTo("goal-9");
    }

    @Test
    void frames_mixedEvents_keepsFrontendEnvelope() {
        // Given
        List<OutputEvent> events = List.of(
                new OutputEvent("goal-1", "run-1", "m1", 1, EventType.MESSAGE,
                        Map.of("event", "todolist_start", "data", Map.of())),
                new OutputEvent("goal-1", "run-1", "m1", 2, EventType.INTERACTION_REQUIRED,
                        Map.of("message", "Confirm?", "toolCallId", "call-1", "toolName", "confirm")),
                new OutputEvent("goal-1", "run-1", "m1", 3, EventType.RESULT, "booked"),
                new OutputEvent("goal-1", "run-1", "m1", 4, EventType.RUN_STATE, RunState.ENDED));

        // When
        List<OutboundFrame> frames = adapter.frames("travel", "conv-1", Flux.fromIterable(events))
                .collectList().block(java.time.Duration.ofSeconds(5));

        // Then
        assertThat(frames).hasSize(4);
        JsonNode first = json(frames.get(0));
        assertThat(first.path("success").asBoolean()).isTrue();
        assertThat(first.path("agent_id").asText()).isEqualTo("travel");
        assertThat(first.path("custom_rsp_data").path("event").asText()).isEqualTo("todolist_start");
        assertThat(json(frames.get(1)).path("custom_rsp_data").path("event").asText()).isEqualTo("interrupt_start");
        assertThat(json(frames.get(1)).path("custom_rsp_data").path("interrupt_id").asText()).isEqualTo("call-1");
        assertThat(json(frames.get(2)).path("custom_rsp_data").path("content").asText()).isEqualTo("booked");
        assertThat(json(frames.get(3)).path("custom_rsp_data").path("event").asText()).isEqualTo("end");
    }

    @Test
    void frames_customEventNamedByOuterType_hidesInternalEvents() {
        // Given
        Map<String, Object> internal = Map.of("type", "controller_output", "index", 0, "payload",
                Map.of("type", "processing", "data", List.of(Map.of("event", "think_chunk"))));
        Map<String, Object> textPayload = Map.of("type", "controller_output", "index", 1, "payload",
                "{\"type\":\"processing\"}");
        List<OutputEvent> events = List.of(
                new OutputEvent("goal-1", "run-1", "m1", 0, EventType.MESSAGE, textPayload),
                new OutputEvent("goal-1", "run-1", "m1", 1, EventType.CUSTOM, internal),
                new OutputEvent("goal-1", "run-1", "m1", 2, EventType.CUSTOM,
                        Map.of("type", "service_lead_out", "payload", Map.of("items", List.of("酒店")))));

        // When
        List<OutboundFrame> frames = adapter.frames("travel", "conv-1", Flux.fromIterable(events))
                .collectList().block(java.time.Duration.ofSeconds(5));

        // Then
        assertThat(frames).hasSize(1);
        assertThat(json(frames.get(0)).path("custom_rsp_data").path("event").asText())
                .isEqualTo("service_lead_out");
    }

    @Test
    void frames_goalEvents_namedForTheUserWithTheGoalId() {
        // Given
        String goalId = "goal-1";
        GoalOutcome outcome = GoalOutcome.ACHIEVED;
        List<OutputEvent> events = List.of(
                new OutputEvent(goalId, "run-0", null, 1, EventType.GOAL_STATE, new GoalStateChange(goalId,
                        GoalStateChange.Kind.CREATED, "预订上海的酒店", null, null, null, null, null)),
                new OutputEvent(goalId, "run-1", "m1", 2, EventType.GOAL_STATE, new GoalStateChange(goalId,
                        GoalStateChange.Kind.WAITING, null, GoalWaitReason.USER_INPUT, null, null, null, null)),
                new OutputEvent(goalId, "run-1", "m1", 3, EventType.GOAL_STATE, new GoalStateChange(goalId,
                        GoalStateChange.Kind.SUSPENDED, null, null, GoalSuspendReason.USER_PAUSED, null, null, null)),
                new OutputEvent(goalId, "run-2", "m2", 4, EventType.GOAL_STATE, new GoalStateChange(goalId,
                        GoalStateChange.Kind.RESUMED, null, null, null, null, null, null)),
                new OutputEvent(goalId, "run-2", "m2", 5, EventType.GOAL_STATE, new GoalStateChange(goalId,
                        GoalStateChange.Kind.CLOSED, null, null, null, outcome, GoalCloseReason.COMPLETED, "已预订")),
                new OutputEvent(goalId, "run-2", "m2", 6, EventType.REMOTE_CALL,
                        new RemoteCallRequest("call-1", "hotel", Map.of())),
                new OutputEvent(goalId, "run-2", "m2", 7, EventType.MESSAGE, Map.of("event", "final_answer_chunk",
                        "content", "已预订")));

        // When
        List<OutboundFrame> frames = adapter.frames("travel", "conv-1", Flux.fromIterable(events))
                .collectList().block(java.time.Duration.ofSeconds(5));

        // Then
        assertThat(frames).hasSize(6);
        List<String> names = new ArrayList<>();
        for (OutboundFrame frame : frames) {
            JsonNode json = json(frame);
            assertThat(json.path("goal_id").asText()).isEqualTo(goalId);
            names.add(json.path("custom_rsp_data").path("event").asText());
        }
        assertThat(names).containsExactly("goal_created", "goal_waiting", "goal_suspended", "goal_resumed",
                "goal_closed", "final_answer_chunk");
        JsonNode created = json(frames.get(0)).path("custom_rsp_data");
        assertThat(created.path("description").asText()).isEqualTo("预订上海的酒店");
        assertThat(json(frames.get(1)).path("custom_rsp_data").path("wait_reason").asText()).isEqualTo("USER_INPUT");
        assertThat(json(frames.get(2)).path("custom_rsp_data").path("suspend_reason").asText())
                .isEqualTo("USER_PAUSED");
        JsonNode closed = json(frames.get(4)).path("custom_rsp_data");
        assertThat(closed.path("outcome").asText()).isEqualTo("ACHIEVED");
        assertThat(closed.path("close_reason").asText()).isEqualTo("COMPLETED");
        assertThat(closed.path("conclusion").asText()).isEqualTo("已预订");
    }

    @Test
    void frames_clarification_namesTheGoalsAndHasNoGoalId() {
        // Given
        List<OutputEvent> events = List.of(new OutputEvent(null, "run-0", "m1", 1, EventType.CLARIFICATION_REQUIRED,
                new Clarification("您指的是哪一项？", List.of(new Clarification.Choice("goal-1", "订酒店"),
                        new Clarification.Choice("goal-2", "查航班")))));

        // When
        List<OutboundFrame> frames = adapter.frames("travel", "conv-1", Flux.fromIterable(events))
                .collectList().block(java.time.Duration.ofSeconds(5));

        // Then
        assertThat(frames).hasSize(1);
        JsonNode json = json(frames.get(0));
        assertThat(json.path("goal_id").asText()).isEmpty();
        JsonNode custom = json.path("custom_rsp_data");
        assertThat(custom.path("event").asText()).isEqualTo("goal_clarification");
        assertThat(custom.path("question").asText()).isEqualTo("您指的是哪一项？");
        assertThat(custom.path("goals")).hasSize(2);
        assertThat(custom.path("goals").get(1).path("goal_id").asText()).isEqualTo("goal-2");
    }

    @Test
    void encodeError_marksEnvelopeAsFailed() throws Exception {
        // Given
        RuntimeError error = RuntimeError.of("UNSUPPORTED", "not supported");

        // When
        OutboundResponse response = adapter.encodeError(error);

        // Then
        JsonNode json = mapper.readTree(String.valueOf(response.body()));
        assertThat(json.path("success").asBoolean()).isFalse();
        assertThat(json.path("error").asText()).isEqualTo("not supported");
    }

    @Test
    void answerOf_nestedBusinessResult_returnsInnerOutput() {
        // Given
        Map<String, Object> core = Map.of("payload", Map.of("result_type", "answer",
                "output", Map.of("type", "deep_agent_result", "output", "{\"success\":true,\"output\":\"flight CA1831\"}")));
        String frame = "{\"success\":true,\"status\":\"succeeded\",\"output\":\"booked H1\"}";

        // When + Then
        assertThat(CustomRestProtocolAdapter.answerOf(core)).isEqualTo("flight CA1831");
        assertThat(CustomRestProtocolAdapter.answerOf(frame)).isEqualTo("booked H1");
        String wrapped = "{\"output\":\"" + frame.replace("\"", "\\\"") + "\",\"success\":true}";
        assertThat(CustomRestProtocolAdapter.answerOf(wrapped)).isEqualTo("booked H1");
        assertThat(CustomRestProtocolAdapter.answerOf("plain text")).isEqualTo("plain text");
    }

    private JsonNode json(OutboundFrame frame) {
        try {
            return mapper.readTree(String.valueOf(frame.data()));
        } catch (java.io.IOException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
