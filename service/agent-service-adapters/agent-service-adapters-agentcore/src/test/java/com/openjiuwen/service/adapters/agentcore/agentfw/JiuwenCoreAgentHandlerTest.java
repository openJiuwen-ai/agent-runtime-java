/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.context.ContextEngine;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.controller.schema.ControllerOutput;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.multitenant.TenantContext;
import com.openjiuwen.core.multitenant.TenantContextHolder;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.session.checkpointer.Checkpointer;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.checkpointer.step.PauseRequestRegistry;
import com.openjiuwen.core.session.checkpointer.step.StepCursor;
import com.openjiuwen.core.session.checkpointer.step.StepStatus;
import com.openjiuwen.core.session.config.Config;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.state.AgentStateCollection;
import com.openjiuwen.core.session.state.SessionStateAccess;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.deep_agent.SessionBusyException;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * JiuwenCoreAgentHandlerTest
 *
 * @since 2026-07-03
 */
class JiuwenCoreAgentHandlerTest {
    @ParameterizedTest
    @CsvSource({"interaction,true", "interaction,false", "__interaction__,true", "__interaction__,false"})
    void coreInterruptKeepsDispatchAndClientContext(String type, boolean hasNestedContext) {
        ToolCallInterruptRequest pending = new ToolCallInterruptRequest();
        pending.setMessage("Confirm this command");
        pending.setToolCallId("call-1");
        pending.setToolName("bash");
        Map<String, Object> context = Map.of("_interrupt_kind", "tool_permission_ask", "command", "echo cleaning");
        context.forEach(pending::putExtraField);
        if (hasNestedContext) {
            pending.putExtraField("context", Map.of("locale", "zh"));
        }
        OutputSchema output = new OutputSchema(type, 0, new InteractionOutput("call-1", pending));
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id") {
            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                return List.<Object>of(output).iterator();
            }
        };
        List<QueryChunk> chunks = new ArrayList<>();

        handler.streamQuery(request("c-core-interrupt", "run"), collectingObserver(chunks));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).getType()).isEqualTo(QueryChunk.TYPE_INTERRUPT);
        assertThat(chunks.get(0).getData()).isInstanceOfSatisfying(Map.class, data -> {
            assertThat(data.get("type")).isEqualTo("__interaction__");
            assertThat(data.get("context")).isEqualTo(pending.getExtraFields());
            assertThat(data.get("toolCallId")).isEqualTo("call-1");
            assertThat(data.get("message")).isEqualTo("Confirm this command");
            assertThat(data.get("payload")).isSameAs(output.getPayload());
        });
        QueryResponse response = handler.toQueryResponse(Map.of("result_type", "interrupt", "state", List.of(output)),
                "c-core-interrupt");
        assertThat(response.getResult()).isInstanceOfSatisfying(Map.class,
                result -> assertThat(result.get("_interrupt")).isEqualTo(chunks.get(0).getData()));
    }

    @Test
    void legacyStreamErrorChunkEmitsNormalizedErrorEventAndTerminatesOnce() {
        Map<String, Object> error = Map.of("type", "error", "error", "failed",
                "code", "ORIGINAL_CODE", "retryable", true);
        var handler = legacyStreamHandler(List.of(error, Map.of("content", "must not be emitted")));
        var observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request("legacy-error", "hello"), observer);

        var chunk = org.mockito.ArgumentCaptor.forClass(QueryChunk.class);
        verify(observer).onNext(chunk.capture());
        assertThat(chunk.getValue().getType()).isEqualTo(QueryChunk.TYPE_ERROR);
        assertThat(chunk.getValue().getData()).isInstanceOfSatisfying(Map.class, data -> {
            assertThat(data).containsEntry("type", "error");
            assertThat(data).containsEntry("error", "failed");
        });
        verify(observer).onError(org.mockito.ArgumentMatchers.argThat(
                failure -> failure instanceof IllegalStateException
                        && "failed".equals(failure.getMessage())));
        verify(observer, org.mockito.Mockito.never()).onComplete();
    }

    @Test
    void legacyStreamReclassifiesResultTypeErrorMapAsFailure() {
        var handler = legacyStreamHandler(List.of(
                Map.of("result_type", "error", "output", "business result"),
                Map.of("content", "must not be emitted")));
        var observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request("legacy-result", "hello"), observer);

        var captured = org.mockito.ArgumentCaptor.forClass(QueryChunk.class);
        verify(observer).onNext(captured.capture());
        assertThat(captured.getValue().getType()).isEqualTo(QueryChunk.TYPE_ERROR);
        assertThat(captured.getValue().getData()).isInstanceOfSatisfying(Map.class, data -> {
            assertThat(data).containsEntry("type", "error");
            assertThat(data).containsEntry("error", "business result");
        });
        verify(observer).onError(org.mockito.ArgumentMatchers.argThat(
                failure -> failure instanceof IllegalStateException
                        && "business result".equals(failure.getMessage())));
        verify(observer, org.mockito.Mockito.never()).onComplete();
        assertThatThrownBy(() -> handler.query(request("legacy-sync-fallback", "hello")))
                .isInstanceOf(IllegalStateException.class).hasMessage("business result");
    }

    @Test
    void legacyStreamReclassifiesAnswerPayloadErrorAsFailure() {
        var handler = legacyStreamHandler(List.of(
                new OutputSchema("answer", 0, Map.of("result_type", "error", "output", "legacy answer")),
                Map.of("content", "must not be emitted")));
        var observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request("legacy-answer-error", "hello"), observer);

        var captured = org.mockito.ArgumentCaptor.forClass(QueryChunk.class);
        verify(observer).onNext(captured.capture());
        assertThat(captured.getValue().getType()).isEqualTo(QueryChunk.TYPE_ERROR);
        assertThat(captured.getValue().getData()).isInstanceOfSatisfying(Map.class, data -> {
            assertThat(data).containsEntry("type", "error");
            assertThat(data).containsEntry("error", "legacy answer");
        });
        verify(observer).onError(org.mockito.ArgumentMatchers.argThat(
                failure -> failure instanceof IllegalStateException
                        && "legacy answer".equals(failure.getMessage())));
        verify(observer, org.mockito.Mockito.never()).onComplete();
    }

    @Test
    void streamErrorPayloadWithFailureFieldsYieldsDescriptor() {
        Map<String, Object> payload = new LinkedHashMap<>(Map.of(
                "result_type", "error",
                "output", "ModelError: model call timeout",
                "failure", Map.of("code", "MODEL_CALL_TIMEOUT", "numericCode", 181008, "retryable", true)
        ));
        var handler = legacyStreamHandler(List.of(new OutputSchema("answer", 0, payload)));
        var observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request("stream-failure", "hello"), observer);

        var chunk = org.mockito.ArgumentCaptor.forClass(QueryChunk.class);
        verify(observer).onNext(chunk.capture());
        assertThat(chunk.getValue().getType()).isEqualTo(QueryChunk.TYPE_ERROR);
        assertThat(chunk.getValue().getData()).isInstanceOfSatisfying(Map.class, data -> {
            assertThat(data).containsEntry("type", "error");
            assertThat(data).containsEntry("error", "ModelError: model call timeout");
            assertThat(data).containsEntry("failure",
                    new AgentFailureDescriptor("MODEL_CALL_TIMEOUT", 181008, true));
        });
        var failure = org.mockito.ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(failure.capture());
        assertThat(failure.getValue()).isInstanceOfSatisfying(AgentExecutionException.class, error -> {
            assertThat(error.getDescriptor()).isEqualTo(
                    new AgentFailureDescriptor("MODEL_CALL_TIMEOUT", 181008, true));
            assertThat(error).hasMessage("ModelError: model call timeout");
        });
        verify(observer, org.mockito.Mockito.never()).onComplete();
    }

    @Test
    void streamErrorChunkWithTopLevelFailureFieldsYieldsDescriptor() {
        Map<String, Object> error = Map.of("type", "error", "output", "rate limited",
                "failure", Map.of("code", "MODEL_CALL_RATE_LIMITED", "numericCode", 181009, "retryable", true));
        var handler = legacyStreamHandler(List.of(error));
        var observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request("stream-top-failure", "hello"), observer);

        var failure = org.mockito.ArgumentCaptor.forClass(Throwable.class);
        verify(observer).onError(failure.capture());
        assertThat(failure.getValue()).isInstanceOfSatisfying(AgentExecutionException.class, thrown ->
                assertThat(thrown.getDescriptor()).isEqualTo(
                        new AgentFailureDescriptor("MODEL_CALL_RATE_LIMITED", 181009, true)));
    }

    @Test
    void syncQueryAnswerPayloadErrorIsRejectedAsFailure() {
        var handler = new JiuwenCoreAgentHandler("unused");
        Map<String, Object> answerError = Map.of("type", "answer",
                "payload", Map.of("result_type", "error", "output", "sync answer failure"));

        assertThatThrownBy(() -> handler.toQueryResponse(answerError, "sync-answer-error"))
                .isInstanceOf(IllegalStateException.class).hasMessage("sync answer failure");
    }

    @Test
    void syncQueryAnswerPayloadFailureFieldsYieldDescriptor() {
        var handler = new JiuwenCoreAgentHandler("unused");
        Map<String, Object> answerError = Map.of("type", "answer",
                "payload", Map.of("result_type", "error", "output", "sync timeout",
                        "failure", Map.of("code", "MODEL_CALL_TIMEOUT", "numericCode", 181008,
                                "retryable", true)));

        assertThatThrownBy(() -> handler.toQueryResponse(answerError, "sync-answer-failure"))
                .isInstanceOfSatisfying(AgentExecutionException.class, failure ->
                        assertThat(failure.getDescriptor()).isEqualTo(
                                new AgentFailureDescriptor("MODEL_CALL_TIMEOUT", 181008, true)));
    }

    @Test
    void legacyControllerOutputErrorItemIsRejectedAsFailure() {
        var handler = new JiuwenCoreAgentHandler("unused");
        var output = new ControllerOutput("task_completion", List.of(
                Map.of("type", "error", "content", "legacy content")));
        // Error items inside a controller output list are failures regardless of catalog.
        assertThatThrownBy(() -> handler.toQueryResponse(output, "legacy-controller"))
                .isInstanceOf(IllegalStateException.class).hasMessage("legacy content");
        // Direct synchronous errors were already failures before model selection was introduced.
        assertThatThrownBy(() -> handler.toQueryResponse(Map.of("result_type", "error"), "legacy-direct"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void syncInvokeAnswerErrorEnvelopeIsRejectedAsFailure() {
        var handler = spy(new JiuwenCoreAgentHandler(new InvokeEchoAgent()));
        OutputSchema answerError = new OutputSchema("answer", 0, Map.of(
                "result_type", "error",
                "output", "invoke answer failure",
                "failure", Map.of("code", "MODEL_CALL_TIMEOUT", "numericCode", 181008,
                        "retryable", true)));
        doAnswer(invocation -> answerError).when(handler).executeAgent(anyMap(), any());

        assertThatThrownBy(() -> handler.query(request("sync-envelope-error", "hello")))
                .isInstanceOfSatisfying(AgentExecutionException.class, failure ->
                        assertThat(failure.getDescriptor()).isEqualTo(
                                new AgentFailureDescriptor("MODEL_CALL_TIMEOUT", 181008, true)));
    }

    private static JiuwenCoreAgentHandler legacyStreamHandler(List<Object> chunks) {
        return new JiuwenCoreAgentHandler("unused") {
            @Override
            protected Object runnerSession(ServeRequest request) {
                return request.getConversationId();
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> modes) {
                return chunks.iterator();
            }
        };
    }

    @Test
    void synchronousFallbackRejectsErrorChunk() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new ErrorStreamingAgent());
        assertThatThrownBy(() -> handler.query(request("c-query-error", "fail")))
                .isInstanceOf(IllegalStateException.class).hasMessage("Connection refused");
    }

    @Test
    @SuppressWarnings("unchecked")
    void passesQueryContextToRunnerInputs() {
        CapturingAgent agent = new CapturingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        ServeRequest request = request("c-inputs", "hello");
        request.setUserId("u1");
        request.setSpaceId("s1");
        request.setTenantId("t1");

        handler.query(request);

        Map<String, Object> inputs = (Map<String, Object>) agent.lastInputs;
        assertThat(inputs).containsEntry("conversation_id", "c-inputs");
        assertThat(inputs).containsEntry("query", "hello");
        assertThat(inputs).containsEntry("user_id", "u1");
        assertThat(inputs).containsEntry("space_id", "s1");
        assertThat(inputs).containsEntry("tenant_id", "t1");
        assertThat((List<Map<String, Object>>) inputs.get("messages")).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void passesNonTextPartsThroughRunContext() {
        String rawBase64 = "TUFSS0VSLURPLU5PVC1MRUFLLTE5MDM1";
        Map<String, Object> urlPart = new LinkedHashMap<>();
        urlPart.put("kind", "url");
        urlPart.put("url", "https://example.com/spec.md");
        urlPart.put("filename", "spec.md");
        urlPart.put("mediaType", "text/markdown");
        Map<String, Object> rawPart = new LinkedHashMap<>();
        rawPart.put("kind", "raw");
        rawPart.put("bytesBase64", rawBase64);
        rawPart.put("byteSize", 26);
        rawPart.put("filename", "contract.pdf");
        rawPart.put("mediaType", "application/pdf");
        Map<String, Object> dataPart = new LinkedHashMap<>();
        dataPart.put("kind", "data");
        dataPart.put("data", Map.of("orderId", "A1024"));
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "please analyze");
        message.put("parts", List.of(Map.of("kind", "text", "text", "please analyze"), urlPart, rawPart, dataPart));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-parts");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        CapturingAgent agent = new CapturingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);
        handler.query(request);

        Map<String, Object> inputs = (Map<String, Object>) agent.lastInputs;
        assertThat(inputs).containsEntry("query", "please analyze");
        Map<String, Object> runContext = (Map<String, Object>) inputs.get("run_context");
        assertThat(runContext).isNotNull();
        List<Map<String, Object>> requestParts =
                (List<Map<String, Object>>) runContext.get("request_parts");
        assertThat(requestParts).hasSize(3);
        assertThat(requestParts.get(0)).containsEntry("kind", "url");
        assertThat(requestParts.get(1)).containsEntry("bytesBase64", rawBase64);
        assertThat(requestParts.get(2)).containsEntry("kind", "data");
    }

    @Test
    @SuppressWarnings("unchecked")
    void passesRawImagePartAsStructuredModelQuery() {
        String rawBase64 = "aW1hZ2U=";
        Map<String, Object> imagePart = new LinkedHashMap<>();
        imagePart.put("kind", "raw");
        imagePart.put("bytesBase64", rawBase64);
        imagePart.put("byteSize", 5L);
        imagePart.put("filename", "screenshot.png");
        imagePart.put("mediaType", "image/png");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "what is on the screenshot");
        message.put("parts", List.of(Map.of("kind", "text", "text", "what is on the screenshot"), imagePart));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-image-input");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        CapturingAgent agent = new CapturingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);
        handler.query(request);

        Map<String, Object> inputs = (Map<String, Object>) agent.lastInputs;
        assertThat(inputs.get("query")).isInstanceOf(List.class);
        List<Map<String, Object>> queryBlocks = (List<Map<String, Object>>) inputs.get("query");
        assertThat(queryBlocks).hasSize(2);
        assertThat(queryBlocks.get(0)).containsEntry("type", "text")
                .containsEntry("text", "what is on the screenshot");
        assertThat(queryBlocks.get(1)).containsEntry("type", "image")
                .containsEntry("mediaType", "image/png")
                .containsEntry("filename", "screenshot.png");
        Map<String, Object> source = (Map<String, Object>) queryBlocks.get(1).get("source");
        assertThat(source).containsEntry("kind", "raw").containsEntry("bytes", rawBase64);

        Map<String, Object> runContext = (Map<String, Object>) inputs.get("run_context");
        assertThat(runContext).isNotNull();
        List<Map<String, Object>> requestParts =
                (List<Map<String, Object>>) runContext.get("request_parts");
        assertThat(requestParts).singleElement().isEqualTo(imagePart);
    }

    @Test
    @SuppressWarnings("unchecked")
    void imageOnlyRequestBuildsStructuredQueryWithoutText() {
        String rawBase64 = "iVBORw0KGgo=";
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "");
        message.put("parts", List.of(Map.of("kind", "raw", "bytesBase64", rawBase64)));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-image-only");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        Object inputs = JiuwenCoreAgentHandler.buildInputs(request);

        Map<String, Object> inputMap = (Map<String, Object>) inputs;
        List<Map<String, Object>> queryBlocks = (List<Map<String, Object>>) inputMap.get("query");
        assertThat(queryBlocks).hasSize(1);
        assertThat(queryBlocks.get(0)).containsEntry("type", "image");
        Map<String, Object> source = (Map<String, Object>) queryBlocks.get(0).get("source");
        assertThat(source).containsEntry("kind", "raw").containsEntry("bytes", rawBase64);
    }

    @Test
    @SuppressWarnings("unchecked")
    void imageOnlyMessageWithoutContentBuildsStructuredQuery() {
        String pngHeaderBase64 = "iVBORw0KGgo=";
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("parts", List.of(Map.of("kind", "raw", "bytesBase64", pngHeaderBase64)));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-image-without-content");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        Object inputs = JiuwenCoreAgentHandler.buildInputs(request);

        Map<String, Object> inputMap = (Map<String, Object>) inputs;
        List<Map<String, Object>> queryBlocks = (List<Map<String, Object>>) inputMap.get("query");
        assertThat(queryBlocks).hasSize(1);
        assertThat(queryBlocks.get(0)).containsEntry("type", "image");
    }

    @Test
    @SuppressWarnings("unchecked")
    void rawPartWithoutImageMagicDoesNotBecomeModelQuery() {
        Map<String, Object> rawPart = Map.of("kind", "raw", "bytesBase64", "aGVsbG8=");
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "analyze the attachment");
        message.put("parts", List.of(rawPart));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-non-image-raw");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        Object inputs = JiuwenCoreAgentHandler.buildInputs(request);

        Map<String, Object> inputMap = (Map<String, Object>) inputs;
        assertThat(inputMap).containsEntry("query", "analyze the attachment");
        Map<String, Object> runContext = (Map<String, Object>) inputMap.get("run_context");
        assertThat((List<Map<String, Object>>) runContext.get("request_parts")).singleElement()
                .isEqualTo(rawPart);
    }

    @Test
    void imagePartWithoutBytesDoesNotBecomeModelQuery() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "analyze this");
        message.put("parts", List.of(Map.of("kind", "raw", "mediaType", "image/png")));
        ServeRequest request = new ServeRequest();
        request.setConversationId("c-image-without-bytes");
        request.setMessages(List.of(message));
        request.setUserId("anonymous");
        request.setSpaceId("default");

        Object inputs = JiuwenCoreAgentHandler.buildInputs(request);

        assertThat(((Map<?, ?>) inputs).get("query")).isEqualTo("analyze this");
    }

    @Test
    void queryWithoutPartsKeepsPlainQuery() {
        CapturingAgent agent = new CapturingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        handler.query(request("c-plain", "hello"));

        Map<String, Object> inputs = (Map<String, Object>) agent.lastInputs;
        assertThat(inputs).containsEntry("query", "hello");
        assertThat(inputs).doesNotContainKey("request_parts");
    }

    @Test
    @SuppressWarnings("unchecked")
    void realRunnerSessionRetainsContextForSameConversation() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        QueryResponse first = handler.query(request("c-core-session", "a"));
        QueryResponse second = handler.query(request("c-core-session", "b"));

        assertThat((Map<String, Object>) first.getResult()).containsEntry("content", "turn1:a");
        assertThat((Map<String, Object>) second.getResult()).containsEntry("content", "turn2:b|prev=a");
    }

    @Test
    void observerCancellationStopsRunnerIteration() {
        CountingAgent agent = new CountingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<QueryChunk> chunks = new ArrayList<>();

        handler.streamQuery(request("c-cancel", "stop"), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
                cancelled.set(true);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        });

        assertThat(chunks).hasSize(1);
        assertThat(agent.nextCount.get()).isEqualTo(1);
    }

    @Test
    void coreErrorOutputTerminatesStreamAsFailure() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new ErrorStreamingAgent());
        List<QueryChunk> chunks = new ArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean completed = new AtomicBoolean(false);

        handler.streamQuery(request("c-stream-error", "fail"), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
                failure.set(error);
            }

            @Override
            public void onComplete() {
                completed.set(true);
            }
        });

        assertThat(chunks).singleElement().satisfies(chunk -> {
            assertThat(chunk.getType()).isEqualTo(QueryChunk.TYPE_ERROR);
            assertThat(chunk.getData()).isInstanceOfSatisfying(Map.class,
                    data -> assertThat(data).containsEntry("type", "error"));
        });
        assertThat(failure.get()).isInstanceOf(IllegalStateException.class).hasMessage("Connection refused");
        assertThat(completed.get()).isFalse();
    }

    @Test
    void queryPreservesCoreBaseErrorDescriptor() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new FailingInvokeAgent());

        assertThatThrownBy(() -> handler.query(request("c-core-error", "fail")))
                .isInstanceOfSatisfying(AgentExecutionException.class, failure -> {
                    assertThat(failure).hasMessage("model unavailable");
                    assertThat(failure.getDescriptor()).isEqualTo(
                            new AgentFailureDescriptor("MODEL_CALL_FAILED", 181001, false));
                });
    }

    @Test
    void queryRunsInlineAndPreservesErrorIdentity() {
        var handler = spy(new JiuwenCoreAgentHandler(new InvokeEchoAgent()));
        Thread caller = Thread.currentThread();
        AssertionError failure = new AssertionError("fatal query failure");
        doAnswer(invocation -> {
            assertThat(Thread.currentThread()).isSameAs(caller);
            throw failure;
        }).when(handler).executeAgent(anyMap(), any());

        assertThatThrownBy(() -> handler.query(request("c-fatal-error", "fail")))
                .isSameAs(failure);
    }

    @Test
    void legacyQueryPreservesRuntimeFailureIdentity() {
        var handler = spy(new JiuwenCoreAgentHandler(new InvokeEchoAgent()));
        UnsupportedOperationException failure = new UnsupportedOperationException("unsupported query");
        doThrow(failure).when(handler).executeAgent(anyMap(), any());

        assertThatThrownBy(() -> handler.query(request("c-runtime-error", "fail")))
                .isSameAs(failure);
    }

    @Test
    void sessionBusyConflictTranslatesToConversationBusyDescriptor() {
        var handler = spy(new JiuwenCoreAgentHandler(new InvokeEchoAgent()));
        doThrow(new SessionBusyException("c-busy-sync")).when(handler).executeAgent(anyMap(), any());

        assertThatThrownBy(() -> handler.query(request("c-busy-sync", "fail")))
                .isInstanceOfSatisfying(AgentExecutionException.class, failure -> {
                    assertThat(failure).hasMessage("Task loop already active for session: c-busy-sync");
                    assertThat(failure.getDescriptor())
                            .isEqualTo(new AgentFailureDescriptor("CONVERSATION_BUSY", null, true));
                });
    }

    @Test
    void streamSessionBusyConflictTranslatesToConversationBusyDescriptor() {
        var handler = spy(new JiuwenCoreAgentHandler(new InvokeEchoAgent()));
        doThrow(new SessionBusyException("c-busy-stream")).when(handler).executeAgentStreaming(anyMap(), any(),
                anyList());
        List<QueryChunk> chunks = new ArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        handler.streamQuery(request("c-busy-stream", "fail"), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
                failure.set(error);
            }

            @Override
            public void onComplete() {
            }
        });

        assertThat(failure.get()).isInstanceOfSatisfying(AgentExecutionException.class, execution -> {
            assertThat(execution.getDescriptor())
                    .isEqualTo(new AgentFailureDescriptor("CONVERSATION_BUSY", null, true));
        });
        assertThat(chunks).singleElement().satisfies(chunk -> {
            assertThat(chunk.getType()).isEqualTo(QueryChunk.TYPE_ERROR);
            assertThat(chunk.getData()).isInstanceOfSatisfying(Map.class, data -> assertThat(data)
                    .containsEntry("failure", new AgentFailureDescriptor("CONVERSATION_BUSY", null, true)));
        });
    }

    @Test
    void queryProvidesStableAgentIdForPlainAgentSession() {
        SessionMetadataAgent agent = new SessionMetadataAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        handler.query(request("c-plain-agent", "hello"));

        assertThat(agent.agentId).isEqualTo("metadata-agent");
    }

    @Test
    void stringAgentIdProvidesStableAgentIdForCoreSession() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("it-agent");

        ServeRequest request = request("c-string-agent", "hello");
        request.setUserId("user-42");
        request.setSpaceId("space-42");
        request.setTenantId("tenant-42");

        Object session = handler.runnerSession(request);

        if (session instanceof AgentSession agentSession) {
            assertThat(agentSession.getAgentId()).isEqualTo("it-agent");
            assertThat(agentSession.getEnv("user_id")).isEqualTo("user-42");
            assertThat(agentSession.getEnv("space_id")).isEqualTo("space-42");
            assertThat(agentSession.getEnv("tenant_id")).isEqualTo("tenant-42");
        }
    }

    @Test
    void cardBackedAgentKeepsLegacyStringSessionByDefault() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new CardBackedAgent());
        ServeRequest request = request("c-card-agent", "hello");
        request.setUserId("card-user");
        request.setSpaceId("card-space");
        request.setTenantId("card-tenant");

        Object session = handler.runnerSession(request);

        assertThat(session).isEqualTo("c-card-agent");
    }

    @Test
    void requestScopedCardBackedAgentSessionCarriesMergedEnvs() {
        RequestScopedHandler handler = new RequestScopedHandler(new ConfigEnvCardBackedAgent());
        ServeRequest request = request("c-card-agent", "hello");
        request.setUserId("card-user");
        request.setSpaceId("card-space");
        request.setTenantId("card-tenant");

        Object session = handler.runnerSession(request);

        if (session instanceof AgentSession agentSession) {
            assertThat(agentSession.getSessionId()).isEqualTo("c-card-agent");
            assertThat(agentSession.getAgentId()).isEqualTo("card-agent");
            assertThat(agentSession.getEnv("feature_flag")).isEqualTo("on");
            assertThat(agentSession.getEnv("user_id")).isEqualTo("card-user");
            assertThat(agentSession.getEnv("space_id")).isEqualTo("card-space");
            assertThat(agentSession.getEnv("tenant_id")).isEqualTo("card-tenant");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncQueryUsesInvokePathWhenAgentSupportsIt() {
        InvokeEchoAgent agent = new InvokeEchoAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        QueryResponse first = handler.query(request("c-invoke-path", "a"));
        QueryResponse second = handler.query(request("c-invoke-path", "b"));

        assertThat(agent.invokeCount.get()).isEqualTo(2);
        assertThat(agent.streamCount.get()).isZero();
        assertThat((Map<String, Object>) first.getResult()).containsEntry("content", "turn1:a");
        assertThat((Map<String, Object>) second.getResult()).containsEntry("content", "turn2:b|prev=a");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonStreamingQueryPreservesAllRemoteInterruptsInOriginalOrder() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        Map<String, Object> rawResult = Map.of("result_type", "interrupt", "state",
                List.of(remoteInterrupt(0, "call-a", "tool-a"), remoteInterrupt(1, "call-b", "tool-b")));

        QueryResponse response = handler.toQueryResponse(rawResult, "c-batch");

        Object rawResponseResult = response.getResult();
        assertThat(rawResponseResult).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) rawResponseResult;
        Map<String, Object> interrupt = (Map<String, Object>) result.get("_interrupt");
        assertThat(interrupt).containsEntry("type", "__interaction__");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        assertThat(items).extracting(item -> item.get("toolCallId")).containsExactly("call-a", "call-b");
        assertThat(items).extracting(item -> item.get("index")).containsExactly(0, 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamingQueryEmitsOneRemoteInterruptBatch() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new ParallelInterruptAgent());
        List<QueryChunk> chunks = new ArrayList<>();

        handler.streamQuery(request("c-stream-batch", "run both"), collectingObserver(chunks));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).getType()).isEqualTo(QueryChunk.TYPE_INTERRUPT);
        Map<String, Object> interrupt = (Map<String, Object>) chunks.get(0).getData();
        assertThat(interrupt).containsEntry("type", "__interaction__");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        assertThat(items).extracting(item -> item.get("toolCallId")).containsExactly("call-a", "call-b");
    }

    @Test
    @SuppressWarnings("unchecked")
    void queryDoesNotTreatBusinessBatchShapeAsInterrupt() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new BusinessItemsAgent());

        QueryResponse response = handler.query(request("c-business-items", "list items"));

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "ok")
                .doesNotContainKey("_interrupt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonStreamingQueryPreservesLocalInterruptPayloadsInBatch() {
        OutputSchema first = interrupt(0, "call-a", "tool-a", "ask_user");
        OutputSchema second = interrupt(1, "call-b", "tool-b", "ask_user");
        assertThat(first.getPayload()).isInstanceOfSatisfying(InteractionOutput.class,
                output -> assertThat(output.getValue()).isInstanceOfSatisfying(ToolCallInterruptRequest.class,
                        request -> request.setPayloadSchema(Map.of("type", "string"))));
        assertThat(second.getPayload()).isInstanceOfSatisfying(InteractionOutput.class,
                output -> assertThat(output.getValue()).isInstanceOfSatisfying(ToolCallInterruptRequest.class,
                        request -> request.setPayloadSchema(Map.of("type", "string"))));
        Map<String, Object> rawResult = Map.of("result_type", "interrupt", "state", List.of(first, second));
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        QueryResponse response = handler.toQueryResponse(rawResult, "c-local-batch");

        Map<String, Object> result = (Map<String, Object>) response.getResult();
        Map<String, Object> interrupt = (Map<String, Object>) result.get("_interrupt");
        assertThat(interrupt).containsEntry("type", "__interaction__");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        assertThat(items).allSatisfy(item -> {
            assertThat(item).containsEntry("type", "__interaction__").containsKey("payload");
            assertThat(item.get("payload")).isInstanceOfSatisfying(InteractionOutput.class,
                    payload -> assertThat(payload.getValue()).isInstanceOfSatisfying(ToolCallInterruptRequest.class,
                            request -> assertThat(request.getPayloadSchema()).containsEntry("type", "string")));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void singleInterruptKeepsLegacyMapShape() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        Map<String, Object> rawResult = Map.of("result_type", "interrupt", "state",
                List.of(remoteInterrupt(0, "call-a", "tool-a")));

        QueryResponse response = handler.toQueryResponse(rawResult, "c-single");

        Map<String, Object> result = (Map<String, Object>) response.getResult();
        Map<String, Object> interrupt = (Map<String, Object>) result.get("_interrupt");
        assertThat(interrupt).containsEntry("toolCallId", "call-a").doesNotContainKey("items");
    }

    @Test
    @SuppressWarnings("unchecked")
    void buildInputsNestsRemoteToolResultsInQueryForMapOnlyAgents() {
        ServeRequest request = request("c-resume", "ignored user text");
        request.setMetadata(Map.of("runtime.remoteToolResults", Map.of("call-a", "result-a", "call-b", "result-b")));

        Object inputs = JiuwenCoreAgentHandler.buildInputs(request);

        assertThat(inputs).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> inputMap = (Map<String, Object>) inputs;
        assertThat(inputMap).containsEntry("conversation_id", "c-resume");
        assertThat(inputMap.get("query")).isInstanceOfSatisfying(InteractiveInput.class, interactiveInput -> {
            assertThat(interactiveInput.getRawInputs()).isNull();
            assertThat(interactiveInput.getUserInputs()).containsOnly(Map.entry("call-a", "result-a"),
                    Map.entry("call-b", "result-b"));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void streamingResumeSupportsMapOnlyAgentSignature() {
        MapInputStreamingAgent agent = new MapInputStreamingAgent();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);
        ServeRequest request = request("c-map-resume", "ignored user text");
        request.setMetadata(Map.of("runtime.remoteToolResults", Map.of("call-a", "result-a")));

        QueryResponse response = handler.query(request);

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "resumed");
        assertThat(agent.lastInputs.get("query")).isInstanceOf(InteractiveInput.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mixedInterruptKindsRemainAvailableForCallerClassification() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        OutputSchema localInterrupt = interrupt(1, "call-b", "tool-b", "ask_user");
        Map<String, Object> rawResult = Map.of("result_type", "interrupt", "state",
                List.of(remoteInterrupt(0, "call-a", "tool-a"), localInterrupt));

        QueryResponse response = handler.toQueryResponse(rawResult, "c-mixed");

        Map<String, Object> result = (Map<String, Object>) response.getResult();
        Map<String, Object> interrupt = (Map<String, Object>) result.get("_interrupt");
        List<Map<String, Object>> items = (List<Map<String, Object>>) interrupt.get("items");
        assertThat(items).extracting(item -> item.get("toolCallId")).containsExactly("call-a", "call-b");
        assertThat(items).extracting(item -> String.valueOf(((Map<?, ?>) item.get("context")).get("_interrupt_kind")))
                .containsExactly("a2a_delegate", "ask_user");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponseExtractsCustomSingleKeyOutput() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        QueryResponse response = handler.toQueryResponse(Map.of("generated_report", "approved"), "c-custom");

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "approved");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponseRecursivelyExtractsNestedOutput() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        Map<String, Object> rawResult = Map.of("output", Map.of("generated_report", "nested"));

        QueryResponse response = handler.toQueryResponse(rawResult, "c-nested");

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "nested");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponseUnwrapsWorkflowOutput() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        WorkflowOutput output = new WorkflowOutput(Map.of("generated_report", "workflow"), null);

        QueryResponse response = handler.toQueryResponse(output, "c-workflow");

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "workflow");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponseUnwrapsControllerOutputMap() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        ControllerOutput output = new ControllerOutput("task_completion", Map.of("generated_report", "controller"));

        QueryResponse response = handler.toQueryResponse(output, "c-controller");

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "controller");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponsePreservesUnknownMultiKeyOutput() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");
        Map<String, Object> rawResult = new LinkedHashMap<>();
        rawResult.put("first", "one");
        rawResult.put("second", "two");

        QueryResponse response = handler.toQueryResponse(rawResult, "c-multi-key");

        assertThat((Map<String, Object>) response.getResult()).containsEntry("content", "{first=one, second=two}");
    }

    @Test
    void streamAggregationExtractsCustomSingleKeyOutput() {
        StringBuilder content = new StringBuilder();
        Map<String, Object> chunk = Map.of("type", "workflow_final", "payload",
                Map.of("output", Map.of("generated_report", "streamed")));

        JiuwenCoreAgentHandler.appendContent(chunk, content);

        assertThat(content).hasToString("streamed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void syncResponseKeepsStandardOutputAndInterruptSemantics() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        QueryResponse standard = handler.toQueryResponse(Map.of("output", "standard", "result_type", "answer"),
                "c-standard");
        assertThat((Map<String, Object>) standard.getResult()).containsEntry("content", "standard");

        InterruptRequest request = new InterruptRequest("confirm", null, "");
        request.putExtraField("step", 1);
        OutputSchema interrupt = new OutputSchema("__interaction__", 0, new InteractionOutput("i-1", request));
        QueryResponse interrupted = handler
                .toQueryResponse(Map.of("result_type", "interrupt", "state", List.of(interrupt)), "c-interrupt");
        Map<String, Object> result = (Map<String, Object>) interrupted.getResult();
        assertThat(result).containsEntry("content", "confirm").containsKey("_interrupt");
    }

    @Test
    @SuppressWarnings("unchecked")
    void workflowStringInteractionBecomesUserFacingInterruptMessage() {
        String prompt = "Agent D expense review requires manual approval for WF-001 because it exceeds policy.";
        OutputSchema interrupt = new OutputSchema("__interaction__", 0,
                new InteractionOutput("manual_approval", prompt));
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        QueryResponse response = handler
                .toQueryResponse(Map.of("result_type", "interrupt", "state", List.of(interrupt)), "c-workflow");

        Map<String, Object> result = (Map<String, Object>) response.getResult();
        assertThat(result).containsEntry("content", prompt);
        assertThat((Map<String, Object>) result.get("_interrupt")).containsEntry("message", prompt)
                .containsEntry("type", "__interaction__");
    }

    private static ServeRequest request(String conversationId, String content) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(conversationId);
        request.setMessages(List.of(Map.of("role", "user", "content", content)));
        request.setUserId("anonymous");
        request.setSpaceId("default");
        return request;
    }

    private static QueryStreamObserver collectingObserver(List<QueryChunk> chunks) {
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static OutputSchema remoteInterrupt(int index, String toolCallId, String toolName) {
        return interrupt(index, toolCallId, toolName, "a2a_delegate");
    }

    private static OutputSchema interrupt(int index, String toolCallId, String toolName, String kind) {
        ToolCallInterruptRequest request = new ToolCallInterruptRequest();
        request.setToolCallId(toolCallId);
        request.setToolName(toolName);
        request.setMessage("message-" + toolCallId);
        request.putExtraField("_interrupt_kind", kind);
        request.putExtraField("agentName", toolName);
        return new OutputSchema("__interaction__", index, new InteractionOutput(toolCallId, request));
    }

    @Test
    void startStartsRunnerAndStopStopsIt() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        handler.start();
        assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isTrue();

        handler.stop();
        assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isFalse();
    }

    @Test
    void startIsIdempotent() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id");

        handler.start();
        handler.start();

        assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isTrue();
        handler.stop();
    }

    @Test
    void startRegistersExternalServicesOnceBeforeRunnerStarts() {
        RecordingRegistrar registrar = new RecordingRegistrar();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id", registrar);

        handler.start();
        handler.start();

        assertThat(registrar.registerToCalls).isZero();
        assertThat(registrar.registerToRunnerCalls).isEqualTo(1);
        handler.stop();
    }

    @Test
    void startExplicitlyInstallsMiddlewareConfiguredRunnerConfig() {
        com.openjiuwen.core.session.checkpointer.CheckpointerConfig checkpointerConfig =
                new com.openjiuwen.core.session.checkpointer.CheckpointerConfig("in_memory", java.util.Map.of());
        com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar registrar =
                mock(com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar.class);
        org.mockito.Mockito.doAnswer(invocation -> {
            RunnerConfig config = invocation.getArgument(0);
            config.setCheckpointerConfig(checkpointerConfig);
            return null;
        }).when(registrar).applyToRunnerConfig(any());
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler("agent-id", registrar, null);

        try {
            handler.start();

            RunnerConfig installed = RunnerConfig.getRunnerConfig();
            assertThat(installed.getCheckpointerConfig()).isSameAs(checkpointerConfig);
            assertThat(Runner.getConfig()).isSameAs(installed);
        } finally {
            handler.stop();
            RunnerConfig.setRunnerConfig(null);
        }
    }

    @Test
    void unexpectedRegistrarFailureAllowsStartupRetry() {
        var registrar = mock(ExternalSvcAdapterRegistrar.class);
        var failure = new UnsupportedOperationException("registration unavailable");
        org.mockito.Mockito.doThrow(failure).doNothing().when(registrar).registerToRunner();
        var handler = new JiuwenCoreAgentHandler("agent-id", registrar);
        try {
            assertThatThrownBy(handler::start).isSameAs(failure);
            assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isFalse();
            handler.start();
            assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isTrue();
            verify(registrar, org.mockito.Mockito.times(2)).registerToRunner();
        } finally {
            handler.stop();
        }
    }

    @Test
    void middlewareFailureAllowsStartupRetry() {
        var middleware = mock(com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar.class);
        var failure = new UnsupportedOperationException("middleware unavailable");
        org.mockito.Mockito.doThrow(failure).doNothing().when(middleware)
                .applyToRunnerConfig(org.mockito.ArgumentMatchers.any());
        var handler = new JiuwenCoreAgentHandler("agent-id", middleware, null);
        try {
            assertThatThrownBy(handler::start).isSameAs(failure);
            assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isFalse();
            handler.start();
            assertThat(JiuwenCoreAgentHandler.isRunnerStarted()).isTrue();
            verify(middleware, org.mockito.Mockito.times(2))
                    .applyToRunnerConfig(org.mockito.ArgumentMatchers.any());
        } finally {
            handler.stop();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearSessionReleasesRunnerSessionMemory() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        handler.query(request("c-reset-session", "a"));
        QueryResponse second = handler.query(request("c-reset-session", "b"));
        assertThat((Map<String, Object>) second.getResult()).containsEntry("content", "turn2:b|prev=a");

        handler.clearSession("c-reset-session");

        QueryResponse third = handler.query(request("c-reset-session", "c"));
        assertThat((Map<String, Object>) third.getResult()).containsEntry("content", "turn1:c");
    }

    @Test
    void clearSessionClearsReActAgentContextEngine() {
        ReActAgent agent = mock(ReActAgent.class);
        ContextEngine contextEngine = mock(ContextEngine.class);
        when(agent.getContextEngine()).thenReturn(contextEngine);
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        handler.clearSession("c-reset-context");

        verify(contextEngine).clearContext(null, "c-reset-context");
    }

    @Test
    void clearSessionResolvesRegisteredAgentContextEngine() {
        String agentId = "registered-reset-context-agent";
        ReActAgent agent = mock(ReActAgent.class);
        ContextEngine contextEngine = mock(ContextEngine.class);
        when(agent.getContextEngine()).thenReturn(contextEngine);
        Runner.resourceMgr().addAgent(AgentCard.builder().id(agentId).name(agentId).build(), () -> agent, null);
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agentId);

        try {
            handler.clearSession("c-registered-reset-context");
            verify(contextEngine).clearContext(null, "c-registered-reset-context");
        } finally {
            Runner.resourceMgr().removeAgent(agentId);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void clearSessionSkipsBlankId() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        handler.query(request("c-blank-clear", "a"));
        QueryResponse second = handler.query(request("c-blank-clear", "b"));
        assertThat((Map<String, Object>) second.getResult()).containsEntry("content", "turn2:b|prev=a");

        handler.clearSession(null);
        handler.clearSession("");
        handler.clearSession("   ");

        QueryResponse third = handler.query(request("c-blank-clear", "c"));
        assertThat((Map<String, Object>) third.getResult()).containsEntry("content", "turn3:c|prev=a,b");
    }

    @Test
    void requestCompletionReleasesPooledSessionContext() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-repro-release-agent")
                .name("c-repro-release-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return true;
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                contextEngine.createContext(null, session);
                return Map.of("output", "ok");
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok"))).iterator();
            }
        };

        String querySession = "c-repro-query-release";
        handler.query(request(querySession, "hello"));
        assertThat(contextEngine.getContexts(querySession))
                .as("query request must not retain pooled session context")
                .isEmpty();

        String streamSession = "c-repro-stream-release";
        handler.streamQuery(request(streamSession, "hello"), collectingObserver(new ArrayList<>()));
        assertThat(contextEngine.getContexts(streamSession))
                .as("stream request must not retain pooled session context")
                .isEmpty();
    }

    @Test
    void concurrentSameSessionRequestReleasesOnlyAfterLastCompletes() throws Exception {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-repro-concurrent-agent")
                .name("c-repro-concurrent-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch allowFirstToFinish = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return true;
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                contextEngine.createContext(null, session);
                if (invocations.incrementAndGet() == 1) {
                    firstEntered.countDown();
                    try {
                        if (!allowFirstToFinish.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("timed out waiting to finish first request");
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted while holding first request", ex);
                    }
                }
                return Map.of("output", "ok");
            }
        };

        String sessionId = "c-repro-concurrent-session";
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(2), runnable -> new Thread(runnable, "issue178-query-test"));
        try {
            Future<QueryResponse> first = pool.submit(() -> handler.query(request(sessionId, "first")));
            assertThat(firstEntered.await(5, TimeUnit.SECONDS)).isTrue();
            Future<QueryResponse> second = pool.submit(() -> handler.query(request(sessionId, "second")));
            second.get(5, TimeUnit.SECONDS);
            assertThat(contextEngine.getContexts(sessionId))
                    .as("in-flight request context must survive another request completion")
                    .isNotEmpty();
            allowFirstToFinish.countDown();
            first.get(5, TimeUnit.SECONDS);
            assertThat(contextEngine.getContexts(sessionId))
                    .as("last request completion must release pooled context")
                    .isEmpty();
        } finally {
            allowFirstToFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void streamCancellationDrainsSourceBeforeReleasingContext() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-cancel-source-agent")
                .name("c-cancel-source-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        AtomicInteger consumed = new AtomicInteger();
        String sessionId = "c-cancel-source";
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return true;
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < 2;
                    }

                    @Override
                    public Object next() {
                        int current = index++;
                        consumed.incrementAndGet();
                        return new OutputSchema("llm_output", current, Map.of("content", "chunk" + current));
                    }
                };
            }
        };
        List<QueryChunk> chunks = new ArrayList<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
                cancelled.set(true);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        handler.streamQuery(request(sessionId, "hello"), observer);

        assertThat(chunks).hasSize(1);
        assertThat(consumed).hasValue(2);
        assertThat(contextEngine.getContexts(sessionId))
                .as("cancelled stream must drain to worker completion before releasing context")
                .isEmpty();
    }

    @Test
    void streamCancellationAbortsDeepAgentTaskLoop() {
        DeepAgent deepAgent = mock(DeepAgent.class);
        when(deepAgent.reactAgent()).thenReturn(mock(ReActAgent.class));
        String sessionId = "c-cancel-deep-agent";
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(deepAgent) {
            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                return List.<Object>of(
                        new OutputSchema("llm_output", 0, Map.of("content", "first")),
                        new OutputSchema("llm_output", 1, Map.of("content", "tail"))).iterator();
            }
        };
        AtomicBoolean cancelled = new AtomicBoolean();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                cancelled.set(true);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        handler.streamQuery(request(sessionId, "hello"), observer);

        verify(deepAgent).requestAbort(sessionId);
    }

    @Test
    void interruptedStreamClearsInterruptFlagDuringDrain() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-interrupt-drain-agent")
                .name("c-interrupt-drain-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        AtomicInteger consumed = new AtomicInteger();
        String sessionId = "c-interrupt-drain";
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        if (Thread.currentThread().isInterrupted()) {
                            throw new IllegalStateException("interrupted during drain");
                        }
                        return index < 2;
                    }

                    @Override
                    public Object next() {
                        int current = index++;
                        consumed.incrementAndGet();
                        return new OutputSchema("llm_output", current, Map.of("content", "chunk" + current));
                    }
                };
            }
        };
        List<QueryChunk> chunks = new ArrayList<>();
        AtomicBoolean interruptedOnce = new AtomicBoolean();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
                if (interruptedOnce.compareAndSet(false, true)) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }
        };

        try {
            handler.streamQuery(request(sessionId, "hello"), observer);

            assertThat(chunks).hasSize(1);
            assertThat(consumed).hasValue(2);
            assertThat(contextEngine.getContexts(sessionId)).isEmpty();
            assertThat(Thread.currentThread().isInterrupted()).isFalse();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void requestCompletionReleasesExecutionAgentOverride() {
        ReActAgent configured = new ReActAgent(AgentCard.builder().id("c-configured-agent")
                .name("c-configured-agent").description("repro").build());
        ReActAgent actual = new ReActAgent(AgentCard.builder().id("c-actual-agent")
                .name("c-actual-agent").description("repro").build());
        ContextEngine actualEngine = actual.getContextEngine();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(configured) {
            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                actualEngine.createContext(null, session);
                return Map.of("output", "ok");
            }

            @Override
            protected Object executionAgent() {
                return actual;
            }
        };

        String sessionId = "c-execution-agent-override";
        handler.query(request(sessionId, "hello"));

        assertThat(actualEngine.getContexts(sessionId))
                .as("release must target the executed agent, not the configured one")
                .isEmpty();
    }

    @Test
    void reactAgentForcesRequestScopedSessionEvenWhenSubclassDisablesHook() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-forced-scoped-agent")
                .name("c-forced-scoped-agent").description("repro").build());
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return false;
            }
        };

        assertThat(handler.runnerSession(request("c-forced-scoped", "hello")))
                .isInstanceOf(AgentSessionApi.class);
    }

    @Test
    void streamErrorDrainsSourceBeforeReleasingContext() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-error-drain-agent")
                .name("c-error-drain-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        AtomicInteger consumed = new AtomicInteger();
        String sessionId = "c-error-drain";
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return true;
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        return index < 2;
                    }

                    @Override
                    public Object next() {
                        int current = index++;
                        consumed.incrementAndGet();
                        if (current == 0) {
                            return new OutputSchema("error", 0,
                                    Map.of("output", "boom", "result_type", "error"));
                        }
                        return new OutputSchema("llm_output", 1, Map.of("content", "tail"));
                    }
                };
            }
        };
        List<Throwable> errors = new ArrayList<>();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
            }

            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }

            @Override
            public void onComplete() {
            }
        };

        handler.streamQuery(request(sessionId, "hello"), observer);

        assertThat(errors).isNotEmpty();
        assertThat(consumed).hasValue(2);
        assertThat(contextEngine.getContexts(sessionId)).isEmpty();
    }

    @Test
    void drainTimeoutReleasesSessionAfterGracePeriodWithoutBlockingRequest() throws Exception {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-drain-timeout-agent")
                .name("c-drain-timeout-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        CountDownLatch drainStarted = new CountDownLatch(1);
        CountDownLatch allowDrain = new CountDownLatch(1);
        AtomicInteger streamCalls = new AtomicInteger();
        String sessionId = "c-drain-timeout";
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected long streamDrainTimeoutMs() {
                return 100L;
            }

            @Override
            protected long pendingReleaseRetryDelayMs() {
                return 1000L;
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                contextEngine.createContext(null, session);
                return Map.of("output", "ok");
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                if (streamCalls.incrementAndGet() > 1) {
                    return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok")))
                            .iterator();
                }
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        if (index == 0) {
                            return true;
                        }
                        drainStarted.countDown();
                        try {
                            allowDrain.await(5, TimeUnit.SECONDS);
                            return false;
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }

                    @Override
                    public Object next() {
                        index = 1;
                        return new OutputSchema("llm_output", 0, Map.of("content", "first"));
                    }
                };
            }
        };
        AtomicBoolean cancelled = new AtomicBoolean();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                cancelled.set(true);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };

        try {
            long startNanos = System.nanoTime();
            handler.streamQuery(request(sessionId, "hello"), observer);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertThat(elapsedMs).isLessThan(2000L);
            assertThat(drainStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(contextEngine.getContexts(sessionId))
                    .as("timed-out drain must keep the runtime during the pending grace period")
                    .isNotEmpty();
            awaitCondition(() -> contextEngine.getContexts(sessionId).isEmpty(), 5000L);
            assertThat(contextEngine.getContexts(sessionId))
                    .as("pending release must not leave the context pool entry forever")
                    .isEmpty();

            handler.query(request(sessionId, "after-timeout"));
            assertThat(contextEngine.getContexts(sessionId))
                    .as("subsequent request must release after a timed-out drain")
                    .isEmpty();
        } finally {
            allowDrain.countDown();
        }
    }

    @Test
    void drainFailureReleasesSessionAfterGracePeriod() throws InterruptedException {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-drain-failure-agent")
                .name("c-drain-failure-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        AtomicInteger streamCalls = new AtomicInteger();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected long pendingReleaseRetryDelayMs() {
                return 1000L;
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                contextEngine.createContext(null, session);
                return Map.of("output", "ok");
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                contextEngine.createContext(null, session);
                if (streamCalls.incrementAndGet() > 1) {
                    return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok")))
                            .iterator();
                }
                return new Iterator<>() {
                    private int index;

                    @Override
                    public boolean hasNext() {
                        if (index == 0) {
                            return true;
                        }
                        throw new IllegalStateException("stream drain failed");
                    }

                    @Override
                    public Object next() {
                        index = 1;
                        return new OutputSchema("llm_output", 0, Map.of("content", "first"));
                    }
                };
            }
        };

        String sessionId = "c-drain-failure-pending";
        AtomicBoolean cancelled = new AtomicBoolean();
        QueryStreamObserver observer = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                cancelled.set(true);
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };
        handler.streamQuery(request(sessionId, "first"), observer);
        assertThat(contextEngine.getContexts(sessionId))
                .as("drain failure must keep context pending instead of racing a release")
                .isNotEmpty();

        awaitCondition(() -> contextEngine.getContexts(sessionId).isEmpty(), 5000L);
        assertThat(contextEngine.getContexts(sessionId))
                .as("pending release must not leave the context pool entry forever")
                .isEmpty();

        handler.query(request(sessionId, "after-drain-failure"));
        assertThat(contextEngine.getContexts(sessionId))
                .as("subsequent request must release after a failed drain")
                .isEmpty();
    }

    @Test
    void blankConversationIdUsesAndReleasesDefaultSessionContext() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-blank-release-agent")
                .name("c-blank-release-agent").description("repro").build());
        ContextEngine contextEngine = agent.getContextEngine();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                AgentSession agentSession = AgentSession.createAgentSession(
                        String.valueOf(inputs.get("conversation_id")), Map.of(), null);
                contextEngine.createContext(null, agentSession);
                return Map.of("output", "ok");
            }
        };

        ServeRequest blankRequest = request("placeholder", "hello");
        blankRequest.setConversationId("");
        handler.query(blankRequest);
        assertThat(contextEngine.getContexts("default_session")).isEmpty();
        assertThat(contextEngine.getContexts("")).isEmpty();
        assertThat(contextEngine.getContexts("null")).isEmpty();

        ServeRequest nullRequest = request("placeholder", "hello");
        nullRequest.setConversationId(null);
        handler.query(nullRequest);
        assertThat(contextEngine.getContexts("default_session")).isEmpty();
        assertThat(contextEngine.getContexts("null")).isEmpty();
    }

    @Test
    void requestCompletionKeepsLegacyBaseAgentContext() {
        ContextEngine contextEngine = mock(ContextEngine.class);
        com.openjiuwen.core.singleagent.legacy.agent.BaseAgent legacyAgent =
                mock(com.openjiuwen.core.singleagent.legacy.agent.BaseAgent.class);
        when(legacyAgent.getContextEngine()).thenReturn(contextEngine);
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(legacyAgent) {
            @Override
            protected boolean useRequestScopedSession(ServeRequest request) {
                return true;
            }

            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                return Map.of("output", "ok");
            }

            @Override
            protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
                    List<StreamMode> streamModes) {
                return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok"))).iterator();
            }
        };

        handler.query(request("c-legacy-context", "hello"));

        verify(contextEngine, org.mockito.Mockito.never()).clearContext(any(), any());
    }

    @Test
    void resumeSessionContinuesFromPersistedBoundary() {
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(checkpointer);
        String sessionId = "c-resume-boundary";
        seedPausedCursor(checkpointer, sessionId, 4L, "TOOL_CALL", "search");
        List<Map<String, Object>> capturedInputs = new ArrayList<>();
        List<Object> capturedSessions = new ArrayList<>();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new ResumeCapturingAgent()) {
            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                capturedInputs.add(inputs);
                capturedSessions.add(session);
                return Map.of("output", "resumed-ok");
            }
        };

        try {
            handler.resumeSession(sessionId);

            assertThat(capturedInputs).hasSize(1);
            assertThat(capturedSessions).hasSize(1);
            assertThat(capturedSessions.get(0)).isEqualTo(sessionId);
            assertThat(capturedInputs.get(0)).containsEntry("query", "[resume]");
            assertThat(capturedInputs.get(0)).containsEntry("conversation_id", sessionId);
            // The paused evidence is cleared and a second resume is rejected.
            assertThatThrownBy(() -> handler.resumeSession(sessionId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Resume rejected");
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(null);
            TenantContextHolder.clearCurrentTenant();
        }
    }

    @Test
    void resumeSessionRoutesNonWhitelistedFailureThroughPausedEvidenceRestore() {
        InMemoryCheckpointer checkpointer = new InMemoryCheckpointer();
        CheckpointerFactory.setDefaultCheckpointer(checkpointer);
        String sessionId = "c-resume-unexpected-failure";
        seedPausedCursor(checkpointer, sessionId, 6L, "TOOL_CALL", "search");
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new ResumeCapturingAgent()) {
            @Override
            protected void continueFromBoundary(String id) {
                throw new UncheckedIOException("unexpected continuation failure",
                        new IOException("simulated"));
            }
        };

        try {
            assertThatThrownBy(() -> handler.resumeSession(sessionId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Resume continuation failed")
                    .hasCauseInstanceOf(UncheckedIOException.class)
                    .satisfies(failure -> {
                        assertThat(failure.getCause().getSuppressed()).isNotEmpty();
                        assertThat(failure.getCause().getSuppressed()[0].getMessage())
                                .contains("Paused evidence not restored");
                    });
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(null);
            TenantContextHolder.clearCurrentTenant();
        }
    }

    @Test
    void resumeSessionRejectsSessionWithoutPausedCursor() {
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        try {
            assertThatThrownBy(() -> handler.resumeSession("c-resume-none"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Resume rejected")
                    .hasMessageContaining("no paused cursor");
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(null);
        }
    }

    @Test
    void resumeSessionRejectsBlankSessionId() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        assertThatThrownBy(() -> handler.resumeSession(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resume a blank session id");
        assertThatThrownBy(() -> handler.resumeSession("  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot resume a blank session id");
    }

    @Test
    void requestPausePublishesIntentToCoreRegistry() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        try {
            handler.requestPause("c-pause-intent", Map.of("reason", "quota"));
            assertThat(PauseRequestRegistry.hasPauseRequest("c-pause-intent")).isTrue();
            assertThat(PauseRequestRegistry.consumePauseRequest("c-pause-intent")).containsEntry("reason", "quota");

            // Blank ids are ignored and never enter the registry.
            handler.requestPause("  ", null);
            handler.requestPause(null, null);
            assertThat(PauseRequestRegistry.hasPauseRequest("")).isFalse();
        } finally {
            PauseRequestRegistry.clearPauseRequest("c-pause-intent");
        }
    }

    @Test
    void requestPauseCarriesTenantFromPauseInfoIntoRegistryKey() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        try {
            // Publishing thread carries no tenant binding; the tenant travels
            // inside the pause info and must land on the tenant-scoped key the
            // executing side resolves from the session.
            handler.requestPause("c-pause-tenant", Map.of("reason", "quota", "tenant_id", "tenant-a"));

            var scoped = TenantContext.builder().tenantId("tenant-a").build();
            TenantContextHolder.setCurrentTenant(scoped);
            assertThat(PauseRequestRegistry.hasPauseRequest("c-pause-tenant")).isTrue();
            assertThat(PauseRequestRegistry.consumePauseRequest("c-pause-tenant"))
                    .containsEntry("reason", "quota")
                    .containsEntry("tenant_id", "tenant-a");

            // A different tenant (or none) must not observe the intent: its
            // consume resolves the bare session key and finds nothing there.
            TenantContextHolder.clearCurrentTenant();
            assertThat(PauseRequestRegistry.consumePauseRequest("c-pause-tenant")).isNull();
        } finally {
            TenantContextHolder.clearCurrentTenant();
            PauseRequestRegistry.clearPauseRequest("c-pause-tenant");
        }
    }

    @Test
    void requestPauseRestoresPreviousTenantBindingAfterPublication() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());
        var previous = TenantContext.builder().tenantId("tenant-prev").build();
        TenantContextHolder.setCurrentTenant(previous);

        try {
            handler.requestPause("c-pause-restore", Map.of("tenant_id", "tenant-a"));

            var current = TenantContextHolder.getCurrentTenant();
            assertThat(current).isNotNull();
            assertThat(current.safeTenantId()).isEqualTo("tenant-prev");
        } finally {
            TenantContextHolder.clearCurrentTenant();
            PauseRequestRegistry.clearPauseRequest("c-pause-restore");
        }
    }

    @Test
    void compactSessionRejectsBlankSessionId() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        assertThatThrownBy(() -> handler.compactSession(null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot compact a blank session id");
        assertThatThrownBy(() -> handler.compactSession("  ", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot compact a blank session id");
    }

    @Test
    void compactSessionRejectsAgentWithoutContextEngine() {
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(new SessionEchoAgent());

        assertThatThrownBy(() -> handler.compactSession("c-compact-no-engine", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("context engine is unavailable");
    }

    @Test
    void compactSessionCompressesThroughContextEngineAndPersists() {
        ReActAgent agent = mock(ReActAgent.class);
        ContextEngine contextEngine = mock(ContextEngine.class);
        when(agent.getContextEngine()).thenReturn(contextEngine);
        when(contextEngine.compressContext(any(), any(), any(), any(), anyMap()))
                .thenReturn(Map.of("result", "compressed"));
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        Map<String, Object> result = handler.compactSession("c-compact-ok", null);

        assertThat(result).containsEntry("session_id", "c-compact-ok");
        assertThat(result).containsEntry("result", "compressed");
        verify(contextEngine).compressContext(any(), any(), any(), any(), anyMap());
        verify(contextEngine).saveContexts(any());
    }

    @Test
    void compactSessionForwardsProcessorTypesAndDefaultsManualTrigger() {
        ReActAgent agent = mock(ReActAgent.class);
        ContextEngine contextEngine = mock(ContextEngine.class);
        when(agent.getContextEngine()).thenReturn(contextEngine);
        when(contextEngine.compressContext(any(), any(), any(), any(), anyMap()))
                .thenReturn("noop");
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        Map<String, Object> result = handler.compactSession("c-compact-opts",
                Map.of("processor_types", List.of("FullCompactProcessor"), "context_id", "main"));

        assertThat(result).containsEntry("result", "noop");
        org.mockito.ArgumentCaptor<Map<String, Object>> kwargsCaptor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(contextEngine).compressContext(
                org.mockito.ArgumentMatchers.eq("main"), any(), org.mockito.ArgumentMatchers.eq("c-compact-opts"),
                org.mockito.ArgumentMatchers.eq(List.of("FullCompactProcessor")), kwargsCaptor.capture());
        assertThat(kwargsCaptor.getValue()).containsEntry("compression_trigger", "manual");
        verify(contextEngine).saveContexts(any());
    }

    @Test
    void compactSessionWrapsCompressionFailure() {
        ReActAgent agent = mock(ReActAgent.class);
        ContextEngine contextEngine = mock(ContextEngine.class);
        when(agent.getContextEngine()).thenReturn(contextEngine);
        when(contextEngine.compressContext(any(), any(), any(), any(), anyMap()))
                .thenThrow(new IllegalStateException("cannot find context"));
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent);

        assertThatThrownBy(() -> handler.compactSession("c-compact-fail", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Session compaction failed")
                .hasMessageContaining("cannot find context");
        verify(contextEngine, org.mockito.Mockito.never()).saveContexts(any());
    }

    @Test
    void compactSessionRestoresReleasedReActAgentContextFromCheckpoint() {
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        String sessionId = "c-compact-after-release";
        AtomicReference<ModelContext> restoredContext = new AtomicReference<>();
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("c-compact-real-agent")
                .name("c-compact-real-agent").description("compact").build()) {
            @Override
            public ModelContext initContext(AgentSessionApi session) {
                ModelContext context = super.initContext(session);
                restoredContext.set(context);
                return context;
            }
        };
        ContextEngine contextEngine = agent.getContextEngine();
        JiuwenCoreAgentHandler handler = new JiuwenCoreAgentHandler(agent) {
            @Override
            protected Object executeAgent(Map<String, Object> inputs, Object session) {
                var context = contextEngine.createContext(null, session);
                context.addMessages(new UserMessage("history before compaction")).toCompletableFuture().join();
                contextEngine.saveContexts(session);
                if (session instanceof AgentSession agentSession) {
                    agentSession.commit();
                }
                return Map.of("output", "ok");
            }
        };

        try {
            handler.query(request(sessionId, "hello"));
            assertThat(contextEngine.getContexts(sessionId)).isEmpty();

            Map<String, Object> result = handler.compactSession(sessionId, null);

            assertThat(result).containsEntry("session_id", sessionId);
            assertThat(result).containsEntry("result", "noop");
            assertThat(restoredContext.get()).isNotNull();
            assertThat(restoredContext.get().getMessages(null, true))
                    .extracting(message -> message.getContentAsString())
                    .contains("history before compaction");
            assertThat(contextEngine.getContexts(sessionId)).isEmpty();
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(null);
        }
    }

    /**
     * Seeds a PAUSED step cursor and its pause metadata into the checkpointer
     * for the given session, mirroring what a runtime pause would persist.
     *
     * @param checkpointer checkpointer receiving the paused evidence
     * @param sessionId session id owning the paused cursor
     * @param seq last completed step seq at pause time
     * @param stepType step type recorded on the cursor
     * @param stepName step name recorded on the cursor
     */
    private static void seedPausedCursor(InMemoryCheckpointer checkpointer, String sessionId, long seq,
            String stepType, String stepName) {
        AgentStateCollection state = new AgentStateCollection();
        TestCheckpointerSession session = new TestCheckpointerSession(sessionId, "agent-resume", state);
        checkpointer.preAgentExecute(session, null);
        checkpointer.stepPaused(session, new StepCursor(seq, stepType, stepName, StepStatus.COMPLETED, 7L),
                Map.of("pausedBy", "test"));
        TenantContextHolder.clearCurrentTenant();
    }

    /** Session fixture for the checkpointer pause seeding, mirroring the core test fixture. */
    private static final class TestCheckpointerSession extends BaseSession {
        private final String fixtureSessionId;
        private final String fixtureAgentId;
        private final SessionStateAccess fixtureState;
        private final Config fixtureConfig;

        private TestCheckpointerSession(String sessionId, String agentId, SessionStateAccess state) {
            this.fixtureSessionId = sessionId;
            this.fixtureAgentId = agentId;
            this.fixtureState = state;
            this.fixtureConfig = new Config();
        }

        @Override
        public String sessionId() {
            return fixtureSessionId;
        }

        @Override
        public SessionStateAccess state() {
            return fixtureState;
        }

        @Override
        public Config config() {
            return fixtureConfig;
        }

        @Override
        public Checkpointer checkpointer() {
            return null;
        }
    }

    /** Test agent instance only used to construct the handler for resume tests. */
    public static class ResumeCapturingAgent extends BaseAgent {
        ResumeCapturingAgent() {
            super(new AgentCard("resume-capture-agent", "resume-capture-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }
    }

    /** Test agent that captures the last runner inputs. */
    public static class CapturingAgent extends BaseAgent {
        private Object lastInputs;

        CapturingAgent() {
            super(new AgentCard("capturing-agent", "capturing-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams a single output chunk and records the inputs.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            this.lastInputs = inputs;
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok"))).iterator();
        }
    }

    /** Test agent that exposes a card like regular ReAct agents. */
    public static class CardBackedAgent extends BaseAgent {
        private final AgentCard card = new AgentCard("card-agent", "Card Agent", "card backed");

        CardBackedAgent() {
            super(new AgentCard("card-agent", "Card Agent", "card backed"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Returns the test agent card.
         *
         * @return card
         */
        @Override
        public AgentCard getCard() {
            return card;
        }
    }

    /** Test handler that opts into request-scoped AgentSessionApi. */
    private static final class RequestScopedHandler extends JiuwenCoreAgentHandler {
        private RequestScopedHandler(Object agent) {
            super(agent);
        }

        @Override
        protected boolean useRequestScopedSession(ServeRequest request) {
            return true;
        }
    }

    /** Card-backed agent with config envs, mirroring Runner's String-session extraction path. */
    public static class ConfigEnvCardBackedAgent extends CardBackedAgent {
        /**
         * Returns config envs that should be merged into the explicit AgentSessionApi path.
         *
         * @return config
         */
        public ConfigWithEnvs getConfig() {
            return new ConfigWithEnvs();
        }
    }

    /** Test config object exposing envs through getEnvs(). */
    public static class ConfigWithEnvs {
        /**
         * Returns static envs for tests.
         *
         * @return envs
         */
        public Map<String, Object> getEnvs() {
            return Map.of("feature_flag", "on", "user_id", "default-user");
        }
    }

    /** Test agent that echoes session history across turns. */
    public static class SessionEchoAgent extends BaseAgent {
        SessionEchoAgent() {
            super(new AgentCard("echo-agent", "echo-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams a reply while persisting conversation history in session state.
         *
         * @param inputs the runner inputs
         * @param session the agent session
         * @param streamModes the requested stream modes
         * @return the output iterator
         */
        @SuppressWarnings("unchecked")
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            Map<String, Object> inputMap = (Map<String, Object>) inputs;
            String query = String.valueOf(inputMap.get("query"));
            Object priorState = session.getState("history");
            List<String> history = priorState instanceof List<?>
                    ? new ArrayList<>((List<String>) priorState)
                    : new ArrayList<>();
            String reply = "turn" + (history.size() + 1) + ":" + query;
            if (!history.isEmpty()) {
                reply += "|prev=" + String.join(",", history);
            }
            history.add(query);
            session.updateState(Map.of("history", history));
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", reply))).iterator();
        }
    }

    /** Test agent that uses invoke instead of streaming. */
    public static class InvokeEchoAgent extends BaseAgent {
        private final AtomicInteger invokeCount = new AtomicInteger();

        private final AtomicInteger streamCount = new AtomicInteger();

        InvokeEchoAgent() {
            super(new AgentCard("invoke-echo-agent", "invoke-echo-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Invokes synchronously while persisting conversation history in session state.
         *
         * @param inputs the runner inputs
         * @param session the agent session
         * @return the invoke result map
         */
        @SuppressWarnings("unchecked")
        public Object invoke(Object inputs, AgentSessionApi session) {
            invokeCount.incrementAndGet();
            Map<String, Object> inputMap = (Map<String, Object>) inputs;
            String query = String.valueOf(inputMap.get("query"));
            Object priorState = session.getState("history");
            List<String> history = priorState instanceof List<?>
                    ? new ArrayList<>((List<String>) priorState)
                    : new ArrayList<>();
            String reply = "turn" + (history.size() + 1) + ":" + query;
            if (!history.isEmpty()) {
                reply += "|prev=" + String.join(",", history);
            }
            history.add(query);
            session.updateState(Map.of("history", history));
            return Map.of("output", reply, "result_type", "answer");
        }

        /**
         * Streams a placeholder chunk and increments the stream counter.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            streamCount.incrementAndGet();
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "stream"))).iterator();
        }
    }

    /**
     * Test agent that emits a fixed number of stream chunks.
     */
    public static class CountingAgent extends BaseAgent {
        private final AtomicInteger nextCount = new AtomicInteger();

        CountingAgent() {
            super(new AgentCard("counting-agent", "counting-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams five numbered chunks for cancellation tests.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return nextCount.get() < 5;
                }

                @Override
                public Object next() {
                    int index = nextCount.incrementAndGet();
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("content", "chunk" + index);
                    return new OutputSchema("llm_output", index, payload);
                }
            };
        }
    }

    /** Test agent that reports a Core streaming failure as an OutputSchema. */
    public static class ErrorStreamingAgent extends BaseAgent {
        ErrorStreamingAgent() {
            super(new AgentCard("error-streaming-agent", "error-streaming-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams one structured failure, matching ReActAgent and DeepAgent behavior.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return List.<Object>of(
                    new OutputSchema("error", 0, Map.of("output", "Connection refused", "result_type", "error")))
                    .iterator();
        }
    }

    /** Test agent that raises a structured AgentCore error. */
    public static class FailingInvokeAgent extends BaseAgent {
        FailingInvokeAgent() {
            super(new AgentCard("failing-invoke-agent", "failing-invoke-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Fails synchronously with a stable Core status.
         *
         * @param inputs inputs
         * @param session session
         * @return never returns
         */
        public Object invoke(Object inputs, AgentSessionApi session) {
            throw new BaseError(StatusCode.MODEL_CALL_FAILED, "model unavailable", null, null);
        }
    }

    /** Test agent with the same strict Map input shape exposed by DeepAgent. */
    public static class MapInputStreamingAgent extends BaseAgent {
        private Map<String, Object> lastInputs;

        MapInputStreamingAgent() {
            super(new AgentCard("map-input-agent", "map-input-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams a resumed response and records the strongly typed inputs.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        @Override
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            this.lastInputs = castMap(inputs);
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "resumed"))).iterator();
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> castMap(Object raw) {
            return raw instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        }
    }

    /** Test agent that emits two independent tool interruptions. */
    public static class ParallelInterruptAgent extends BaseAgent {
        ParallelInterruptAgent() {
            super(new AgentCard("parallel-interrupt-agent", "parallel-interrupt-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams two remote interruptions.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes stream modes
         * @return interruption iterator
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return List.<Object>of(remoteInterrupt(0, "call-a", "tool-a"), remoteInterrupt(1, "call-b", "tool-b"))
                    .iterator();
        }
    }

    /** Test agent that returns an ordinary business map matching the batch field names. */
    public static class BusinessItemsAgent extends BaseAgent {
        BusinessItemsAgent() {
            super(new AgentCard("business-items-agent", "business-items-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams one ordinary business result.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes stream modes
         * @return business result iterator
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            return List.<Object>of(Map.of("batchId", "business-batch", "items",
                    List.of(Map.of("name", "business-item")), "content", "ok")).iterator();
        }
    }

    /**
     * Test agent that records session metadata from {@link AgentSessionApi}.
     */
    public static class SessionMetadataAgent extends BaseAgent {
        private String agentId;

        SessionMetadataAgent() {
            super(new AgentCard("metadata-agent", "metadata-agent", "test"));
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        /**
         * Streams a single chunk and captures the resolved agent id.
         *
         * @param inputs inputs
         * @param session session
         * @param streamModes streamModes
         * @return Iterator<Object>
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> streamModes) {
            if (session instanceof AgentSession agentSession) {
                this.agentId = String.valueOf(agentSession.getAgentId());
            }
            return List.<Object>of(new OutputSchema("llm_output", 0, Map.of("content", "ok"))).iterator();
        }
    }

    private static final class RecordingRegistrar implements ExternalSvcAdapterRegistrar {
        private int registerToCalls;

        private int registerToRunnerCalls;

        @Override
        public void registerTo(RunnerConfig runnerConfig) {
            registerToCalls++;
        }

        @Override
        public void registerToRunner() {
            registerToRunnerCalls++;
        }
    }

    private static void awaitCondition(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
    }
}
