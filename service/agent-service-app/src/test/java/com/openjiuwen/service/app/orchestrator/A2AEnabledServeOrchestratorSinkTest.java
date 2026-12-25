/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.lifecycle.StreamCancellationHandle;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P0 tests for orchestrator sink forwarding and the basic async resume flow.
 *
 * @since 0.1.0
 */
class A2AEnabledServeOrchestratorSinkTest {
    private static final String SHADOW_PREFIX = "shadow:test-agent:";

    @Test
    @SuppressWarnings("unchecked")
    void orchestratorForwardsSinkFactsAndReceiptsToCoordinator() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = pendingClient();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, mock(AgentHandler.class), client,
                mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);
        orchestrator.batchCoordinator().execute(batch(), request("parent-sink"), mock(QueryStreamObserver.class))
                .join();
        Map<String, Object> snapshot = shadowSnapshot(store, "parent-sink");
        String correlationId = String.valueOf(shadowMember(snapshot, 0).get("correlationId"));

        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.factsOnly(correlationId,
                TaskState.TASK_STATE_COMPLETED, "remote-a", 9_999_999L)))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);
        AsyncTerminalTask complete = AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "answer"));
        assertThat(orchestrator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.onTerminalTask(complete)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(shadowMember(shadowSnapshot(store, "parent-sink"), 0))
                .containsEntry("state", "COMPLETED")
                .containsEntry("bodyState", "COMPLETE")
                .containsEntry("result", "answer");
    }

    @Test
    @SuppressWarnings("unchecked")
    void basicAsyncFlowSubmitsPendingThenResumesAfterCompleteTerminal() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        AgentHandler handler = mock(AgentHandler.class);
        A2ATaskContinuation continuation = mock(A2ATaskContinuation.class);
        RemoteAgentCaller client = pendingClient();
        ActiveStreamRegistry registry = mock(ActiveStreamRegistry.class);
        when(registry.register(anyString())).thenReturn(mock(StreamCancellationHandle.class));
        A2AEnabledServeOrchestrator orchestrator = new A2AEnabledServeOrchestrator(handler, store, client, registry,
                "test-agent", 3, 10, 30, continuation);
        orchestrator.enableAsyncDelegation(true);
        List<ServeRequest> resumedRequests = new ArrayList<>();
        stubResumeContinuation(continuation, orchestrator, resumedRequests);
        stubTwoRunAgent(handler);
        CollectingObserver firstObserver = new CollectingObserver();

        orchestrator.streamQuery(request("parent-flow"), firstObserver);

        Map<String, Object> snapshot = shadowSnapshot(store, "parent-flow");
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(snapshot, 0).get("correlationId"));
        assertThat(snapshot).containsEntry("state", "WAITING_REMOTE");
        saveParentWaiting(store, "parent-flow", batchId);
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "available result"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.batchCoordinator().markWaitingPersisted("parent-flow", batchId, roundToken))
                .isTrue();
        assertThat(orchestrator.batchCoordinator().markRoundExited("parent-flow", batchId, roundToken))
                .isTrue();

        assertThat(firstObserver.errors).isEmpty();
        assertThat(resumedRequests).hasSize(1);
        assertThat(resumedRequests.get(0).getMetadata())
                .containsEntry("runtime.a2a.preClaimed", batchId)
                .containsEntry("runtime.remoteBatchId", batchId);
        verify(handler, times(2)).streamQuery(any(), any());
        assertThat(store.get(SHADOW_PREFIX + "parent-flow")).isNull();
    }

    @Test
    void enableAsyncDelegationPropagatesToContinuation() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        A2ATaskContinuation continuation = mock(A2ATaskContinuation.class);
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, mock(AgentHandler.class), pendingClient(),
                continuation);

        orchestrator.enableAsyncDelegation(true);

        verify(continuation).configureAsyncDelegation(true, null);
    }

    @Test
    void sinkForwardingWithoutActiveBatchReturnsRetryable() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, mock(AgentHandler.class), pendingClient(),
                mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);

        assertThat(orchestrator.onAccepted(new AsyncAccepted("unknown-correlation", "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.UNKNOWN_CORRELATION);
        assertThat(store.get(SHADOW_PREFIX + "unknown")).isNull();
    }

    @Test
    void configureAsyncTimeoutsForwardsToBatchCoordinator() {
        A2AEnabledServeOrchestrator orchestrator = orchestrator(new InMemoryTaskStore(), mock(AgentHandler.class),
                pendingClient(), mock(A2ATaskContinuation.class));

        orchestrator.configureAsyncTimeouts(5_000L, 20_000L);

        RemoteInvocationBatchCoordinator coordinator = orchestrator.batchCoordinator();
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(coordinator,
                "executionNoticeTimeoutMs")).isEqualTo(5_000L);
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(coordinator, "resultTimeoutMs"))
                .isEqualTo(20_000L);
    }

    @Test
    void orchestratorForwardsClosedListenerRegistration() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        A2AEnabledServeOrchestrator orchestrator = orchestrator(store, mock(AgentHandler.class), pendingClient(),
                mock(A2ATaskContinuation.class));
        orchestrator.enableAsyncDelegation(true);
        List<String> closed = new ArrayList<>();
        orchestrator.registerClosedListener(closed::add);
        String parentTaskId = "parent-closed-forward";
        orchestrator.batchCoordinator().execute(batch(), request(parentTaskId), mock(QueryStreamObserver.class))
                .join();
        Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(snapshot, 0).get("correlationId"));
        saveParentWaiting(store, parentTaskId, batchId);
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "done")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.batchCoordinator().markWaitingPersisted(parentTaskId, batchId, roundToken))
                .isTrue();
        assertThat(orchestrator.batchCoordinator().markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(closed).isEmpty();

        ServeRequest resumeRequest = request(parentTaskId);
        resumeRequest.getMetadata().put("runtime.remoteToolResults", Map.of("call-a", "done"));
        resumeRequest.getMetadata().put("runtime.remoteBatchId", batchId);
        orchestrator.batchCoordinator().completeResume(resumeRequest);

        assertThat(closed).containsExactly(correlationId);
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
    }

    @Test
    void asyncResumeFalseStreamingDirectDeliveryCleansShadowIndexAndClaim() {
        DirectSetup setup = prepareAsyncDirect("parent-direct-stream", true);
        ServeRequest preClaimed = setup.continuations().get(0);
        CollectingObserver observer = new CollectingObserver();

        setup.orchestrator().streamQuery(preClaimed, observer);

        assertThat(observer.chunks).hasSize(1);
        assertThat(observer.chunks.get(0).getType()).isEqualTo(QueryChunk.TYPE_CHUNK);
        assertThat(observer.chunks.get(0).getData()).isEqualTo("direct answer");
        assertThat(observer.isCompleted).isTrue();
        assertThat(observer.errors).isEmpty();
        assertThat(setup.store().get(SHADOW_PREFIX + "parent-direct-stream")).isNull();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-stream",
                setup.batchId())).isFalse();
        assertThat(setup.continuations()).hasSize(1);
        verify(setup.handler(), times(1)).streamQuery(any(), any());

        CollectingObserver secondRoundObserver = new CollectingObserver();
        setup.orchestrator().streamQuery(request("parent-direct-stream"), secondRoundObserver);
        Map<String, Object> secondSnapshot = shadowSnapshot(setup.store(), "parent-direct-stream");
        assertThat(secondSnapshot.get("batchId")).isNotEqualTo(setup.batchId());
        assertThat(secondRoundObserver.chunks).anyMatch(chunk -> QueryChunk.TYPE_INTERRUPT.equals(chunk.getType()));
        assertThat(setup.continuations()).hasSize(1);
        String secondCorrelation = String.valueOf(shadowMember(secondSnapshot, 0).get("correlationId"));
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(secondCorrelation, "remote-b")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void asyncResumeFalseQueryDirectDeliveryCleansShadowIndexAndClaim() {
        DirectSetup setup = prepareAsyncDirect("parent-direct-query", false);
        ServeRequest preClaimed = setup.continuations().get(0);
        when(setup.handler().query(any())).thenThrow(new IllegalStateException("agent must not be re-invoked"));

        QueryResponse response = setup.orchestrator().query(preClaimed);

        assertThat(response.getResult()).isInstanceOf(Map.class);
        Map<String, Object> result = (Map<String, Object>) response.getResult();
        assertThat(result).containsEntry("role", "assistant").containsEntry("content", "direct answer");
        assertThat(setup.store().get(SHADOW_PREFIX + "parent-direct-query")).isNull();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-query",
                setup.batchId())).isFalse();
        assertThat(setup.continuations()).hasSize(1);
        verify(setup.handler(), never()).query(any());
    }

    @Test
    void asyncResumeFalseCancelledBeforeDeliveryKeepsShadow() {
        DirectSetup setup = prepareAsyncDirect("parent-direct-cancel", true);
        ServeRequest preClaimed = setup.continuations().get(0);
        CancellingObserver cancelling = new CancellingObserver();

        setup.orchestrator().streamQuery(preClaimed, cancelling);

        assertThat(cancelling.chunks).isEmpty();
        assertThat(shadowSnapshot(setup.store(), "parent-direct-cancel")).containsEntry("state", "READY_TO_RESUME");
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-cancel",
                setup.batchId())).isFalse();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-other")))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);

        assertThat(setup.orchestrator().batchCoordinator().tryAdvance("parent-direct-cancel", setup.batchId(),
                setup.roundToken())).isTrue();
        assertThat(setup.continuations()).hasSize(2);
        ServeRequest retryRequest = setup.continuations().get(1);
        CollectingObserver retryObserver = new CollectingObserver();

        setup.orchestrator().streamQuery(retryRequest, retryObserver);

        assertThat(retryObserver.chunks).hasSize(1);
        assertThat(retryObserver.chunks.get(0).getData()).isEqualTo("direct answer");
        assertThat(retryObserver.isCompleted).isTrue();
        assertThat(setup.continuations()).hasSize(2);
        assertThat(setup.store().get(SHADOW_PREFIX + "parent-direct-cancel")).isNull();
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-cancel",
                setup.batchId())).isFalse();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.CLOSED);
    }

    @Test
    void asyncResumeFalseOnNextFailureKeepsShadowAndRethrows() {
        QueryStreamObserver failing = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                throw new IllegalStateException("onNext boom");
            }

            @Override
            public void onComplete() {
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
        DirectSetup setup = prepareAsyncDirect("parent-direct-next-throw", true);
        ServeRequest preClaimed = setup.continuations().get(0);

        assertThatThrownBy(() -> setup.orchestrator().streamQuery(preClaimed, failing))
                .isInstanceOf(IllegalStateException.class).hasMessage("onNext boom");

        assertThat(shadowSnapshot(setup.store(), "parent-direct-next-throw"))
                .containsEntry("state", "READY_TO_RESUME");
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-next-throw",
                setup.batchId())).isFalse();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-other")))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(setup.orchestrator().batchCoordinator().tryAdvance("parent-direct-next-throw", setup.batchId(),
                setup.roundToken())).isTrue();
        assertThat(setup.continuations()).hasSize(2);
        CollectingObserver retryObserver = new CollectingObserver();
        setup.orchestrator().streamQuery(setup.continuations().get(1), retryObserver);
        assertThat(retryObserver.chunks).hasSize(1);
        assertThat(retryObserver.chunks.get(0).getData()).isEqualTo("direct answer");
        assertThat(setup.store().get(SHADOW_PREFIX + "parent-direct-next-throw")).isNull();
    }

    @Test
    void asyncResumeFalseStreamingOnCompleteFailureKeepsShadowForRetry() {
        QueryStreamObserver failing = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
            }

            @Override
            public void onComplete() {
                throw new IllegalStateException("onComplete boom");
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
        DirectSetup setup = prepareAsyncDirect("parent-direct-complete-keeps", true);
        ServeRequest preClaimed = setup.continuations().get(0);

        assertThatThrownBy(() -> setup.orchestrator().streamQuery(preClaimed, failing))
                .isInstanceOf(IllegalStateException.class).hasMessage("onComplete boom");

        assertThat(shadowSnapshot(setup.store(), "parent-direct-complete-keeps"))
                .containsEntry("state", "READY_TO_RESUME");
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-complete-keeps",
                setup.batchId())).isFalse();
        assertThat(setup.orchestrator().onAccepted(new AsyncAccepted(setup.correlationId(), "remote-other")))
                .isEqualTo(AsyncDelegationReceipt.CONFLICT);
    }

    @Test
    void asyncResumeFalseOnCompleteFailureKeepsOriginalError() {
        InMemoryTaskStore realStore = new InMemoryTaskStore();
        TaskStore flakyStore = mock(TaskStore.class, delegatesTo(realStore));
        DirectSetup setup = prepareAsyncDirect("parent-direct-complete-throw", true, flakyStore);
        assertThat(setup.continuations()).hasSize(1);
        doThrow(new IllegalStateException("cleanup save failed")).when(flakyStore).save(any(), anyBoolean());
        QueryStreamObserver failing = new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
            }

            @Override
            public void onComplete() {
                throw new IllegalStateException("onComplete boom");
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
        ServeRequest preClaimed = setup.continuations().get(0);

        assertThatThrownBy(() -> setup.orchestrator().streamQuery(preClaimed, failing))
                .isInstanceOf(IllegalStateException.class).hasMessage("onComplete boom");

        assertThat(shadowSnapshot(realStore, "parent-direct-complete-throw")).containsEntry("state", "RESUMING");
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-complete-throw",
                setup.batchId())).isTrue();

        doAnswer(invocation -> {
            realStore.save(invocation.getArgument(0), invocation.getArgument(1));
            return null;
        }).when(flakyStore).save(any(), anyBoolean());
        setup.orchestrator().batchCoordinator().releaseDirectDeliveryForRetry(preClaimed, setup.batchId());

        assertThat(shadowSnapshot(realStore, "parent-direct-complete-throw"))
                .containsEntry("state", "READY_TO_RESUME");
        assertThat(setup.orchestrator().batchCoordinator().hasValidResumeClaim("parent-direct-complete-throw",
                setup.batchId())).isFalse();
    }

    private static DirectSetup prepareAsyncDirect(String parentTaskId, boolean isStream) {
        return prepareAsyncDirect(parentTaskId, isStream, new InMemoryTaskStore());
    }

    private static DirectSetup prepareAsyncDirect(String parentTaskId, boolean isStream, TaskStore store) {
        AgentHandler handler = mock(AgentHandler.class);
        A2ATaskContinuation continuation = mock(A2ATaskContinuation.class);
        ActiveStreamRegistry registry = mock(ActiveStreamRegistry.class);
        when(registry.register(anyString())).thenReturn(mock(StreamCancellationHandle.class));
        A2AEnabledServeOrchestrator orchestrator = new A2AEnabledServeOrchestrator(handler, store, pendingClient(),
                registry, "test-agent", 3, 10, 30, continuation);
        orchestrator.enableAsyncDelegation(true);
        List<ServeRequest> continuations = new ArrayList<>();
        doAnswer(invocation -> {
            continuations.add(invocation.getArgument(0));
            return null;
        }).when(continuation).submit(any());
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                    "type", "__interaction__", "toolCallId", "call-a", "toolName", "tool-a",
                    "message", "go", "context", Map.of("_interrupt_kind", "a2a_delegate",
                            "agentName", "agent-a", "resume", false))));
            observer.onComplete();
            return null;
        }).when(handler).streamQuery(any(), any());
        ServeRequest firstRequest = request(parentTaskId);
        firstRequest.setStream(isStream);
        orchestrator.streamQuery(firstRequest, new CollectingObserver());
        Map<String, Object> snapshot = shadowSnapshot(store, parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(snapshot, 0).get("correlationId"));
        saveParentWaiting(store, parentTaskId, batchId);
        assertThat(orchestrator.onAccepted(new AsyncAccepted(correlationId, "remote-a")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.onTerminalTask(AsyncTerminalTask.complete(correlationId,
                completedTask("remote-a", "direct answer"))))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(orchestrator.batchCoordinator().markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(orchestrator.batchCoordinator().markRoundExited(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(continuations).hasSize(1);
        return new DirectSetup(store, orchestrator, handler, continuation, continuations, parentTaskId, batchId,
                roundToken, correlationId);
    }

    private record DirectSetup(TaskStore store, A2AEnabledServeOrchestrator orchestrator, AgentHandler handler,
            A2ATaskContinuation continuation, List<ServeRequest> continuations, String parentTaskId, String batchId,
            String roundToken, String correlationId) {
    }

    private static final class CancellingObserver extends CollectingObserver {
        private final AtomicInteger checks = new AtomicInteger();

        @Override
        public boolean isCancelled() {
            return checks.getAndIncrement() > 0;
        }
    }

    private static void stubResumeContinuation(A2ATaskContinuation continuation,
            A2AEnabledServeOrchestrator orchestrator, List<ServeRequest> resumedRequests) {
        AtomicReference<A2AEnabledServeOrchestrator> orchestratorRef = new AtomicReference<>(orchestrator);
        doAnswer(invocation -> {
            ServeRequest resumeRequest = invocation.getArgument(0);
            resumedRequests.add(resumeRequest);
            orchestratorRef.get().streamQuery(resumeRequest, new CollectingObserver());
            return null;
        }).when(continuation).submit(any());
    }

    private static void stubTwoRunAgent(AgentHandler handler) {
        AtomicInteger agentRuns = new AtomicInteger();
        doAnswer(invocation -> {
            QueryStreamObserver observer = invocation.getArgument(1);
            if (agentRuns.getAndIncrement() == 0) {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, Map.of(
                        "type", "__interaction__", "toolCallId", "call-a", "toolName", "tool-a",
                        "message", "go", "context", Map.of("_interrupt_kind", "a2a_delegate",
                                "agentName", "agent-a", "resume", true))));
            } else {
                observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, "final"));
            }
            observer.onComplete();
            return null;
        }).when(handler).streamQuery(any(), any());
    }

    private static A2AEnabledServeOrchestrator orchestrator(TaskStore store, AgentHandler handler,
            RemoteAgentCaller client, A2ATaskContinuation continuation) {
        ActiveStreamRegistry registry = mock(ActiveStreamRegistry.class);
        when(registry.register(anyString())).thenReturn(mock(StreamCancellationHandle.class));
        return new A2AEnabledServeOrchestrator(handler, store, client, registry, "test-agent", 3, 10, 30,
                continuation);
    }

    private static RemoteAgentCaller pendingClient() {
        RemoteAgentCaller client = mock(RemoteAgentCaller.class);
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            String correlationId = String.valueOf(call.metadata().get("runtime.a2a.correlationId"));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("runtime.a2a.correlationId", correlationId);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                    "DELEGATION_PENDING", null, null, null, metadata));
        });
        return client;
    }

    private static ServeRequest request(String parentTaskId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.parentTaskId", parentTaskId);
        request.setMetadata(metadata);
        return request;
    }

    private static Map<String, Object> batch() {
        return Map.of("items", List.of(Map.of("index", 0, "toolCallId", "call-a", "toolName", "tool-a",
                "message", "message-call-a", "context", Map.of("_interrupt_kind", "a2a_delegate",
                        "agentName", "agent-a"))));
    }

    private static Task completedTask(String taskId, String result) {
        Artifact terminal = Artifact.builder().artifactId("terminal-" + taskId).parts(new TextPart(result)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED)).artifacts(List.of(terminal)).build();
    }

    private static void saveParentWaiting(TaskStore store, String parentTaskId, String batchId) {
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("batchId", batchId);
        interrupt.put("type", "__interaction__");
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                .metadata(Map.of("_interrupt", interrupt)).build();
        Task task = Task.builder().id(parentTaskId).contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
        store.save(task, true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowSnapshot(TaskStore store, String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        assertThat(shadow).isNotNull();
        return (Map<String, Object>) shadow.metadata().get("_remote_batch");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> shadowMember(Map<String, Object> snapshot, int index) {
        return ((List<Map<String, Object>>) snapshot.get("members")).get(index);
    }

    private static class CollectingObserver implements QueryStreamObserver {
        final List<QueryChunk> chunks = new ArrayList<>();

        final List<Throwable> errors = new ArrayList<>();

        boolean isCompleted;

        @Override
        public void onNext(QueryChunk chunk) {
            chunks.add(chunk);
        }

        @Override
        public void onComplete() {
            isCompleted = true;
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    }
}
