/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncAccepted;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncFailure;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncTerminalTask;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.BodyState;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.FailureCategory;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Contract tests for the app-internal asynchronous delegation sink.
 *
 * @since 0.1.0
 */
class RemoteAsyncDelegationSinkContractTest {
    @Test
    void sinkExposesFourBusinessFactsAndClosedHookWithoutQueryErrorBranch() {
        Set<String> methodNames = Arrays.stream(RemoteAsyncDelegationSink.class.getDeclaredMethods())
                .filter(method -> !method.isSynthetic() && !Modifier.isStatic(method.getModifiers()))
                .map(Method::getName)
                .collect(Collectors.toSet());
        assertThat(methodNames).containsExactlyInAnyOrder("onAccepted", "onInputRequired", "onTerminalTask",
                "onRejectedOrFailed", "registerClosedListener");
        for (Method method : RemoteAsyncDelegationSink.class.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers()) || method.isSynthetic()) {
                continue;
            }
            if ("registerClosedListener".equals(method.getName())) {
                assertThat(method.getReturnType()).isEqualTo(void.class);
                assertThat(method.getParameterTypes())
                        .containsExactly(RemoteAsyncDelegationSink.AsyncClosedListener.class);
                assertThat(method.isDefault()).isTrue();
                continue;
            }
            assertThat(method.getReturnType()).isEqualTo(AsyncDelegationReceipt.class);
        }
        Set<String> nestedTypeNames = Arrays.stream(RemoteAsyncDelegationSink.class.getDeclaredClasses())
                .map(Class::getSimpleName)
                .collect(Collectors.toSet());
        assertThat(nestedTypeNames).doesNotContain("AsyncQueryError", "QueryAttribution", "QueryIntent")
                .contains("AsyncClosedListener");
        assertThat(AsyncDelegationReceipt.values()).containsExactly(AsyncDelegationReceipt.PERSISTED,
                AsyncDelegationReceipt.IDEMPOTENT, AsyncDelegationReceipt.CONFLICT,
                AsyncDelegationReceipt.UNKNOWN_CORRELATION, AsyncDelegationReceipt.CLOSED,
                AsyncDelegationReceipt.RETRYABLE);
        assertThat(BodyState.values()).containsExactly(BodyState.COMPLETE, BodyState.FACTS_ONLY);
        assertThat(FailureCategory.values()).containsExactly(FailureCategory.REJECTED, FailureCategory.FAILED);
    }

    @Test
    void allSinkBranchesReturnStructuredReceipts() {
        List<String> calls = new ArrayList<>();
        RemoteAsyncDelegationSink sink = new RemoteAsyncDelegationSink() {
            @Override
            public AsyncDelegationReceipt onAccepted(AsyncAccepted accepted) {
                calls.add("accepted:" + accepted.remoteTaskId());
                return AsyncDelegationReceipt.PERSISTED;
            }

            @Override
            public AsyncDelegationReceipt onInputRequired(AsyncInputRequired input) {
                calls.add("input:" + input.remoteTaskId());
                return AsyncDelegationReceipt.IDEMPOTENT;
            }

            @Override
            public AsyncDelegationReceipt onTerminalTask(AsyncTerminalTask terminal) {
                calls.add("terminal:" + terminal.bodyState());
                return AsyncDelegationReceipt.CONFLICT;
            }

            @Override
            public AsyncDelegationReceipt onRejectedOrFailed(AsyncFailure failure) {
                calls.add("failure:" + failure.category());
                return AsyncDelegationReceipt.RETRYABLE;
            }
        };

        assertThat(sink.onAccepted(new AsyncAccepted("corr-1", "remote-1")))
                .isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(sink.onInputRequired(new AsyncInputRequired("corr-1",
                task("remote-1", TaskState.TASK_STATE_INPUT_REQUIRED)))).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(sink.onTerminalTask(AsyncTerminalTask.complete("corr-1",
                task("remote-1", TaskState.TASK_STATE_COMPLETED)))).isEqualTo(AsyncDelegationReceipt.CONFLICT);
        assertThat(sink.onRejectedOrFailed(new AsyncFailure("corr-1", FailureCategory.REJECTED, "denied")))
                .isEqualTo(AsyncDelegationReceipt.RETRYABLE);
        assertThat(calls).containsExactly("accepted:remote-1", "input:remote-1", "terminal:COMPLETE",
                "failure:REJECTED");
        sink.registerClosedListener(ignored -> calls.add("closed:" + ignored));
        assertThat(calls).hasSize(4);
    }

    @Test
    void acceptedRequiresCorrelationIdAndRemoteTaskId() {
        AsyncAccepted accepted = new AsyncAccepted("corr-1", "remote-1");
        assertThat(accepted.correlationId()).isEqualTo("corr-1");
        assertThat(accepted.remoteTaskId()).isEqualTo("remote-1");
        assertThat(accepted.isExecutionNotice()).isTrue();
        assertThat(new AsyncAccepted("corr-1", "remote-1", false).isExecutionNotice()).isFalse();
        AsyncAccepted bindingOnly = AsyncAccepted.bindingOnly("corr-1", "remote-1");
        assertThat(bindingOnly.correlationId()).isEqualTo("corr-1");
        assertThat(bindingOnly.remoteTaskId()).isEqualTo("remote-1");
        assertThat(bindingOnly.isExecutionNotice()).isFalse();

        assertThatThrownBy(() -> new AsyncAccepted(null, "remote-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncAccepted(" ", "remote-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncAccepted("corr-1", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncAccepted("corr-1", "  ")).isInstanceOf(IllegalArgumentException.class);
        assertThatCode(() -> new AsyncAccepted("corr-1", "remote-1", true)).doesNotThrowAnyException();
        assertThatThrownBy(() -> AsyncAccepted.bindingOnly(null, "remote-1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncAccepted.bindingOnly("corr-1", " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void inputRequiredRequiresCompleteConsistentInterruptedTask() {
        Task inputTask = task("remote-input", TaskState.TASK_STATE_INPUT_REQUIRED);
        AsyncInputRequired input = new AsyncInputRequired("corr-1", inputTask);
        assertThat(input.task()).isSameAs(inputTask);
        assertThat(input.remoteTaskId()).isEqualTo("remote-input");
        assertThat(new AsyncInputRequired("corr-1", task("remote-auth", TaskState.TASK_STATE_AUTH_REQUIRED))
                .remoteTaskId()).isEqualTo("remote-auth");

        assertThatThrownBy(() -> new AsyncInputRequired(" ", inputTask))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncInputRequired("corr-1", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncInputRequired("corr-1", task("", TaskState.TASK_STATE_INPUT_REQUIRED)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncInputRequired("corr-1", task("remote-1", TaskState.TASK_STATE_WORKING)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncInputRequired("corr-1", task("remote-1", TaskState.TASK_STATE_COMPLETED)))
                .isInstanceOf(IllegalArgumentException.class);
        Task missingStatus = mock(Task.class);
        when(missingStatus.id()).thenReturn("remote-1");
        when(missingStatus.status()).thenReturn(null);
        assertThatThrownBy(() -> new AsyncInputRequired("corr-1", missingStatus))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void terminalCompleteRequiresTerminalTaskAndDerivesTaskFields() {
        Task completed = task("remote-complete", TaskState.TASK_STATE_COMPLETED);
        AsyncTerminalTask terminal = AsyncTerminalTask.complete("corr-1", completed);
        assertThat(terminal.correlationId()).isEqualTo("corr-1");
        assertThat(terminal.bodyState()).isEqualTo(BodyState.COMPLETE);
        assertThat(terminal.task()).isSameAs(completed);
        assertThat(terminal.terminalState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(terminal.remoteTaskId()).isEqualTo("remote-complete");
        assertThat(terminal.deadlineMillisEpoch()).isZero();

        AsyncTerminalTask failed = AsyncTerminalTask.complete("corr-2",
                task("remote-failed", TaskState.TASK_STATE_FAILED));
        assertThat(failed.terminalState()).isEqualTo(TaskState.TASK_STATE_FAILED);
        AsyncTerminalTask withDeadline = AsyncTerminalTask.complete("corr-3", completed, 1234L);
        assertThat(withDeadline.deadlineMillisEpoch()).isEqualTo(1234L);

        assertThatThrownBy(() -> AsyncTerminalTask.complete(" ", completed))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.complete("corr-1", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.complete("corr-1", task("", TaskState.TASK_STATE_COMPLETED)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.complete("corr-1",
                task("remote-1", TaskState.TASK_STATE_WORKING))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.complete("corr-1",
                task("remote-1", TaskState.TASK_STATE_INPUT_REQUIRED))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncTerminalTask("corr-1", BodyState.COMPLETE, completed, null, "other",
                0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncTerminalTask("corr-1", BodyState.COMPLETE, completed,
                TaskState.TASK_STATE_FAILED, null, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncTerminalTask("corr-1", BodyState.COMPLETE, completed, null, null,
                -1L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void terminalFactsOnlyRequiresTerminalFactsAndValidatesOptionalTask() {
        AsyncTerminalTask terminal = AsyncTerminalTask.factsOnly("corr-1", TaskState.TASK_STATE_COMPLETED,
                "remote-1", 4567L);
        assertThat(terminal.bodyState()).isEqualTo(BodyState.FACTS_ONLY);
        assertThat(terminal.task()).isNull();
        assertThat(terminal.terminalState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(terminal.remoteTaskId()).isEqualTo("remote-1");
        assertThat(terminal.deadlineMillisEpoch()).isEqualTo(4567L);
        assertThat(AsyncTerminalTask.factsOnly("corr-1", TaskState.TASK_STATE_COMPLETED, "remote-1", 0L)
                .deadlineMillisEpoch()).isZero();

        Task factsTask = task("remote-2", TaskState.TASK_STATE_COMPLETED);
        AsyncTerminalTask withTask = AsyncTerminalTask.factsOnly("corr-2", factsTask, 4567L);
        assertThat(withTask.bodyState()).isEqualTo(BodyState.FACTS_ONLY);
        assertThat(withTask.task()).isSameAs(factsTask);
        assertThat(withTask.terminalState()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(withTask.remoteTaskId()).isEqualTo("remote-2");

        Task consistentTask = task("remote-1", TaskState.TASK_STATE_FAILED);
        AsyncTerminalTask consistent = new AsyncTerminalTask("corr-1", BodyState.FACTS_ONLY, consistentTask,
                TaskState.TASK_STATE_FAILED, "remote-1", 4567L);
        assertThat(consistent.remoteTaskId()).isEqualTo("remote-1");

        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1", null, "remote-1", 4567L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1", TaskState.TASK_STATE_WORKING, "remote-1",
                4567L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1", TaskState.TASK_STATE_COMPLETED, " ",
                4567L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1", TaskState.TASK_STATE_COMPLETED,
                "remote-1", -1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1", null, 4567L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AsyncTerminalTask.factsOnly("corr-1",
                task("remote-1", TaskState.TASK_STATE_WORKING), 4567L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncTerminalTask("corr-1", BodyState.FACTS_ONLY,
                task("other", TaskState.TASK_STATE_FAILED), TaskState.TASK_STATE_FAILED, "remote-1",
                4567L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncTerminalTask("corr-1", BodyState.FACTS_ONLY,
                task("remote-1", TaskState.TASK_STATE_COMPLETED), TaskState.TASK_STATE_FAILED, "remote-1",
                4567L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void failureExposesGenericFieldsOnly() {
        Set<String> componentNames = Arrays.stream(AsyncFailure.class.getRecordComponents())
                .map(java.lang.reflect.RecordComponent::getName).collect(Collectors.toSet());
        assertThat(componentNames).containsExactlyInAnyOrder("correlationId", "category", "reason",
                "remoteTaskId", "code");

        AsyncFailure minimal = new AsyncFailure("corr-1", FailureCategory.FAILED, "connection lost");
        assertThat(minimal.correlationId()).isEqualTo("corr-1");
        assertThat(minimal.category()).isEqualTo(FailureCategory.FAILED);
        assertThat(minimal.reason()).isEqualTo("connection lost");
        assertThat(minimal.remoteTaskId()).isNull();
        assertThat(minimal.code()).isNull();

        AsyncFailure failure = new AsyncFailure("corr-2", FailureCategory.REJECTED, "authorization denied",
                "remote-2", "AUTH_DENIED");
        assertThat(failure.correlationId()).isEqualTo("corr-2");
        assertThat(failure.category()).isEqualTo(FailureCategory.REJECTED);
        assertThat(failure.reason()).isEqualTo("authorization denied");
        assertThat(failure.remoteTaskId()).isEqualTo("remote-2");
        assertThat(failure.code()).isEqualTo("AUTH_DENIED");

        AsyncFailure blankRemote = new AsyncFailure("corr-3", FailureCategory.FAILED, "failed", " ", "  ");
        assertThat(blankRemote.remoteTaskId()).isNull();
        assertThat(blankRemote.code()).isNull();

        assertThatThrownBy(() -> new AsyncFailure(" ", FailureCategory.FAILED, "failed"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncFailure("corr-1", null, "failed"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AsyncFailure("corr-1", FailureCategory.FAILED, " "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parentGatePermitClosesOnce() {
        AtomicBoolean closed = new AtomicBoolean();
        AtomicInteger acquired = new AtomicInteger();
        AsyncParentGate gate = parentTaskId -> {
            assertThat(parentTaskId).isEqualTo("parent-1");
            acquired.incrementAndGet();
            return () -> closed.set(true);
        };
        try (AsyncParentGate.Permit permit = gate.acquire("parent-1")) {
            assertThat(permit).isNotNull();
        }
        assertThat(acquired.get()).isEqualTo(1);
        assertThat(closed.get()).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void genericFailureFieldsDriveStateAcrossIndependentBatches() {
        InMemoryTaskStore store = new InMemoryTaskStore();
        RemoteAgentCaller client = mock(RemoteAgentCaller.class);
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            String correlationId = String.valueOf(call.metadata().get("runtime.a2a.correlationId"));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("runtime.a2a.correlationId", correlationId);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                    RemoteCallOutcome.DELEGATION_PENDING_CATEGORY, null, null, null, metadata));
        });
        RemoteInvocationBatchCoordinator coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent",
                2, 10, 30, request -> { }, null, null);
        coordinator.enableAsyncDelegation(true);
        coordinator.execute(batch(), request("parent-a"), mock(QueryStreamObserver.class)).join();
        coordinator.execute(batch(), request("parent-b"), mock(QueryStreamObserver.class)).join();
        String correlationA = correlationOf(store, "parent-a");
        String correlationB = correlationOf(store, "parent-b");

        AsyncFailure failureA = new AsyncFailure(correlationA, FailureCategory.REJECTED, "denied", "remote-a",
                "AUTH_DENIED");
        AsyncFailure failureB = new AsyncFailure(correlationB, FailureCategory.REJECTED, "denied", "remote-a",
                "AUTH_DENIED");
        assertThat(coordinator.onRejectedOrFailed(failureA)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onRejectedOrFailed(failureB)).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(coordinator.onRejectedOrFailed(failureA)).isEqualTo(AsyncDelegationReceipt.IDEMPOTENT);
        assertThat(coordinator.onRejectedOrFailed(new AsyncFailure(correlationA, FailureCategory.REJECTED,
                "different", "remote-a", "AUTH_DENIED"))).isEqualTo(AsyncDelegationReceipt.CONFLICT);

        Map<String, Object> memberA = memberOf(store, "parent-a");
        Map<String, Object> memberB = memberOf(store, "parent-b");
        assertThat(memberA).containsEntry("state", "FAILED").containsEntry("resultCategory", "REMOTE_REJECTED");
        assertThat(memberB).containsEntry("state", "FAILED").containsEntry("resultCategory", "REMOTE_REJECTED");
        assertThat(memberA.get("result")).isEqualTo(memberB.get("result"));
        assertThat((Map<String, Object>) memberA.get("terminalFact"))
                .containsEntry("factType", "FAILURE")
                .containsEntry("category", "REJECTED")
                .containsEntry("reason", "denied")
                .containsEntry("remoteTaskId", "remote-a")
                .containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");
        assertThat((Map<String, Object>) memberB.get("terminalFact")).containsEntry("code", "AUTH_DENIED")
                .doesNotContainKeys("details", "displayMessage", "deniedTargets", "decisionId", "denialDetails",
                        "tokenExpiresAt");
    }

    private static String correlationOf(InMemoryTaskStore store, String parentTaskId) {
        return String.valueOf(memberOf(store, parentTaskId).get("correlationId"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> memberOf(InMemoryTaskStore store, String parentTaskId) {
        Task shadow = store.get("shadow:test-agent:" + parentTaskId);
        assertThat(shadow).isNotNull();
        Map<String, Object> snapshot = (Map<String, Object>) shadow.metadata().get("_remote_batch");
        return ((List<Map<String, Object>>) snapshot.get("members")).get(0);
    }

    private static ServeRequest request(String parentTaskId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        request.setMetadata(new LinkedHashMap<>(Map.of("runtime.parentTaskId", parentTaskId)));
        return request;
    }

    private static Map<String, Object> batch() {
        return Map.of("items", List.of(Map.of("index", 0, "toolCallId", "call-a", "toolName", "tool-a",
                "message", "go", "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-a"))));
    }

    private static Task task(String id, TaskState state) {
        return Task.builder().id(id).contextId("context-1").status(new TaskStatus(state)).build();
    }
}
