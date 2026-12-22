/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.dto.ServeRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Verifies history seeding and resume output shaping in {@link HistoryAwareCoreAgentHandler}.
 */
class HistoryAwareCoreAgentHandlerTest {

    private ReActAgent react;
    private ContextEngine engine;
    private ModelContext context;
    private DeepAgent agent;
    private HistoryAwareCoreAgentHandler handler;

    @BeforeEach
    void setUp() {
        react = mock(ReActAgent.class);
        engine = mock(ContextEngine.class);
        context = mock(ModelContext.class);
        when(react.getContextEngine()).thenReturn(engine);
        when(context.length()).thenReturn(0);
        when(context.addMessages(anyList())).thenReturn(CompletableFuture.completedFuture(null));
        agent = mock(DeepAgent.class);
        when(agent.reactAgent()).thenReturn(react);
        handler = new HistoryAwareCoreAgentHandler(agent);
    }

    @Test
    void resumedOutputKeepsInterruptStatesAsTheStreamPayload() {
        Map<String, Object> interrupted = Map.of("result_type", "interrupt", "state", List.of("s1", "s2"));
        Iterator<Object> output = HistoryAwareCoreAgentHandler.resumedOutput(interrupted);
        assertEquals(List.of("s1", "s2"), list(output));
    }

    @Test
    void resumedOutputRejectsAnInterruptionWithoutState() {
        Map<String, Object> broken = Map.of("result_type", "interrupt", "state", List.of());
        assertThrows(IllegalStateException.class, () -> HistoryAwareCoreAgentHandler.resumedOutput(broken));
    }

    @Test
    void resumedOutputWrapsAnErrorResult() {
        Map<String, Object> error = Map.of("result_type", "error", "code", 7);
        Iterator<Object> output = HistoryAwareCoreAgentHandler.resumedOutput(error);
        OutputSchema schema = assertInstanceOf(OutputSchema.class, output.next());
        assertEquals("error", schema.getType());
        assertEquals(0, schema.getIndex());
    }

    @Test
    void resumedOutputPassesThroughAnyOtherResult() {
        Iterator<Object> output = HistoryAwareCoreAgentHandler.resumedOutput("plain");
        assertEquals("plain", output.next());
    }

    @Test
    void resumedOutputRejectsAnEmptyResult() {
        assertThrows(NullPointerException.class, () -> HistoryAwareCoreAgentHandler.resumedOutput(null));
    }

    @Test
    void restoreHistorySeedsPriorTurnsButNotTheCurrentOne() {
        when(engine.getContext(null, "session-1")).thenReturn(context);
        handler.restoreHistory(request("session-1", List.of(
                message("user", "first question"),
                message("assistant", "first answer"),
                message("tool", "tool output"),
                message("user", "current question"))));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<BaseMessage>> captor = ArgumentCaptor.forClass(List.class);
        verify(context).addMessages(captor.capture());
        List<BaseMessage> seeded = captor.getValue();
        assertEquals(3, seeded.size());
        assertInstanceOf(UserMessage.class, seeded.get(0));
        assertInstanceOf(AssistantMessage.class, seeded.get(1));
        assertInstanceOf(ToolMessage.class, seeded.get(2));
    }

    @Test
    void restoreHistoryCreatesTheContextWhenCoreHasNone() {
        when(engine.getContext(null, "session-2")).thenReturn(null);
        when(react.initContext(any(AgentSession.class))).thenReturn(context);
        handler.restoreHistory(request("session-2", List.of(
                message("user", "earlier"),
                message("user", "current"))));
        verify(react).initContext(any(AgentSession.class));
        verify(context).addMessages(anyList());
    }

    @Test
    void restoreHistorySkipsAConversationCoreAlreadyKnows() {
        ModelContext populated = mock(ModelContext.class);
        when(populated.length()).thenReturn(4);
        when(engine.getContext(null, "session-3")).thenReturn(populated);
        handler.restoreHistory(request("session-3", List.of(
                message("user", "earlier"),
                message("user", "current"))));
        verify(populated, never()).addMessages(anyList());
        verify(react, never()).initContext(any());
    }

    @Test
    void restoreHistorySkipsRemoteToolResultCarryingRequests() {
        ServeRequest request = request("session-4", List.of(
                message("user", "earlier"),
                message("user", "current")));
        request.getMetadata().put("runtime.remoteToolResults", "present");
        handler.restoreHistory(request);
        verify(engine, never()).getContext(any(), anyString());
    }

    @Test
    void restoreHistorySkipsRequestsWithoutAConversation() {
        handler.restoreHistory(request(null, List.of(
                message("user", "earlier"),
                message("user", "current"))));
        handler.restoreHistory(request("  ", List.of(
                message("user", "earlier"),
                message("user", "current"))));
        handler.restoreHistory(request("session-5", null));
        handler.restoreHistory(request("session-6", List.of(message("user", "only the current turn"))));
        verify(engine, never()).getContext(any(), anyString());
    }

    @Test
    void restoreHistoryRequiresACoreRuntimeThatExposesItsConversation() {
        when(agent.reactAgent()).thenReturn(new Object());
        assertThrows(IllegalStateException.class, () -> handler.restoreHistory(request("session-7", List.of(
                message("user", "earlier"),
                message("user", "current")))));
    }

    private static ServeRequest request(String conversationId, List<Map<String, Object>> messages) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        request.setMessages(messages);
        return request;
    }

    private static Map<String, Object> message(String role, String content) {
        return Map.of("role", role, "content", content);
    }

    private static List<Object> list(Iterator<?> iterator) {
        List<Object> values = new ArrayList<>();
        iterator.forEachRemaining(value -> values.add(value));
        return values;
    }
}
