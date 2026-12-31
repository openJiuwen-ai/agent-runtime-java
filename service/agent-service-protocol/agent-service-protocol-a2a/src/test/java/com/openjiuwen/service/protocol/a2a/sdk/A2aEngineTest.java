/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import static com.openjiuwen.service.protocol.a2a.sdk.A2aProtocolIntegrationTest.input;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.openjiuwen.service.engine.DefaultRuntimeEngine;
import com.openjiuwen.service.goal.InMemoryGoalService;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.engine.GoalAgentRegistration;
import com.openjiuwen.service.spec.engine.GoalRunObserver;
import com.openjiuwen.service.spec.engine.InputDecision;
import com.openjiuwen.service.spec.engine.Target;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.goal.GoalCloseReason;
import com.openjiuwen.service.spec.goal.GoalOutcome;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.security.AuthorizationResult;
import com.openjiuwen.service.spec.security.FineGrainedAuthorizer;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.MessageSendConfiguration;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskNotFoundError;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Exercises A2A task updates against the runtime engine.
 *
 * @since 0.1.6
 */
class A2aEngineTest {
    private static final TrustedSubject USER = new TrustedSubject("tenant", "user", "space", "project");
    private static final Duration TIMEOUT = Duration.ofSeconds(6);

    private final InMemoryGoalService goals = new InMemoryGoalService();
    private final AtomicInteger calls = new AtomicInteger();
    private Consumer<GoalRunObserver> action = observer -> { };
    private final AgentHandler handler = new AgentHandler() {
        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            calls.incrementAndGet();
            action.accept(assertInstanceOf(GoalRunObserver.class, observer));
            observer.onComplete(new QueryResponse(Map.of("payload", "{\"output\":\"booked\"}", "token", "private"),
                    request.getConversationId()));
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            throw new UnsupportedOperationException();
        }
    };
    private String denied;
    private InputDecision decision = InputDecision.newGoal();
    private final FineGrainedAuthorizer policy = request -> (request.resource() + "." + request.action()).equals(denied)
            ? AuthorizationResult.deny("revoked") : AuthorizationResult.allow();
    private final DefaultRuntimeEngine engine = new DefaultRuntimeEngine(
            id -> new GoalAgentRegistration("plain".equals(id) ? null : context -> decision,
                    () -> handler), null, goals, 2, java.time.Clock.systemUTC(), 1, policy);
    private final InMemoryTaskStore store = new InMemoryTaskStore();
    private final A2aAgent agent = new A2aAgent("travel", store, engine, policy, null);

    @AfterEach
    void close() {
        agent.close();
        engine.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void continuationChecksPermissionAndKeepsArtifacts(boolean isExplicit) {
        denied = "goal.subscribe";
        Task first = agent.send(input(null, "M1"), USER).block(TIMEOUT);
        String goal = A2aTaskMapper.binding(first).goalId();
        assertThatThrownBy(() -> agent.subscribe(new TaskIdParams(goal), USER).blockFirst(TIMEOUT))
                .isInstanceOf(TaskNotFoundError.class);
        assertThat(first.status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        assertThat(first.id()).isEqualTo(goal);
        assertThat(first.artifacts().get(0).parts()).containsExactly(new TextPart("booked"));
        decision = InputDecision.continueGoal(goal);
        var continuation = input(isExplicit ? goal : null, "M2");
        denied = "task.reply";
        assertThatThrownBy(() -> agent.send(continuation, USER).block(TIMEOUT)).isInstanceOf(TaskNotFoundError.class);
        assertThat(calls).hasValue(1);
        assertThat(agent.get(new TaskQueryParams(goal), USER)).isEqualTo(first);

        // A refused input must not consume the message ID or the right to continue.
        denied = null;
        action = observer -> closeGoal(observer.context().goalId());
        var reply = agent.stream(continuation, USER).collectList().block(TIMEOUT);
        assertThat(reply.get(reply.size() - 2)).isInstanceOf(TaskArtifactUpdateEvent.class);
        assertThat(reply.get(reply.size() - 1)).isInstanceOfSatisfying(TaskStatusUpdateEvent.class,
                status -> assertThat(status.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED));
        Task current = agent.get(new TaskQueryParams(goal), USER);
        assertThat(current.history()).hasSize(2);
        assertThat(current.artifacts()).hasSize(2);
        assertThat(agent.get(new TaskQueryParams(goal, 0), USER).history()).isEmpty();
        assertThat(agent.get(new TaskQueryParams(goal, 1), USER).history()).containsExactly(current.history().get(1));
        assertThatThrownBy(() -> agent.send(input(goal, "M3"), USER).block(TIMEOUT))
                .isInstanceOf(InvalidParamsError.class);
        assertThat(calls).hasValue(2);
    }

    @Test
    void closingWithoutAnActiveRunDoesNotWaitForAnotherResult() {
        Task task = agent.send(input(null, "M1"), USER).block(TIMEOUT);
        assertThat(task.status().state()).isEqualTo(TaskState.TASK_STATE_WORKING);
        var feed = agent.subscribe(new TaskIdParams(task.id()), USER).collectList().timeout(TIMEOUT).toFuture();
        closeGoal(task.id());
        assertThat(feed.join()).hasSize(2);
        assertThat(agent.get(new TaskQueryParams(task.id()), USER).status().state())
                .isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThatThrownBy(() -> agent.send(input(task.id(), "M2"), USER).block(TIMEOUT))
                .isInstanceOf(InvalidParamsError.class);
    }

    @Test
    void immediateReturnIncludesIdentityBeforeCapacityIsAvailable() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        var release = new CompletableFuture<Void>();
        action = observer -> {
            entered.countDown();
            release.orTimeout(8, TimeUnit.SECONDS).join();
            closeGoal(observer.context().goalId());
        };
        try {
            Task first = immediate("M1");
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            Task queued = immediate("M2");
            assertThat(queued.id()).isNotEqualTo(first.id()).isEqualTo(A2aTaskMapper.binding(queued).goalId());
            assertThat(calls).hasValue(1);
            release.complete(null);
            await().atMost(TIMEOUT).untilAsserted(() -> {
                assertThat(store.get(queued.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
                assertThat(store.get(first.id()).status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            });
            assertThat(calls).hasValue(2);
        } finally {
            release.complete(null);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedSaveDoesNotReplayInputOrExposeUncommittedResults(boolean isFirstWrite) {
        var writes = new AtomicInteger();
        var broken = new InMemoryTaskStore() {
            @Override
            public void save(Task task, boolean isReplicated) {
                int attempt = writes.incrementAndGet();
                if (isFirstWrite ? attempt == 1 : !task.artifacts().isEmpty()) {
                    throw new IllegalStateException("store unavailable");
                }
                super.save(task, isReplicated);
            }
        };
        var goal = new CompletableFuture<String>();
        action = observer -> {
            goal.complete(observer.context().goalId());
            closeGoal(observer.context().goalId());
        };
        try (A2aAgent isolated = new A2aAgent("travel", broken, engine, policy, null)) {
            assertThatThrownBy(() -> isolated.send(input(null, "m"), USER).block(TIMEOUT))
                    .isInstanceOf(IllegalStateException.class);
            var read = new TaskQueryParams(goal.orTimeout(5, TimeUnit.SECONDS).join());
            if (isFirstWrite) {
                assertThat(writes).hasValue(1);
                assertThatThrownBy(() -> isolated.get(read, USER)).isInstanceOf(TaskNotFoundError.class);
            } else {
                // Storage still has the last good write, but it no longer represents current progress.
                assertThat(broken.get(read.id()).status().state().isFinal()).isFalse();
                assertThat(broken.get(read.id()).artifacts()).isEmpty();
                assertThatThrownBy(() -> isolated.get(read, USER))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("unconfirmed");
                assertThatThrownBy(() -> isolated.subscribe(new TaskIdParams(read.id()), USER).blockFirst(TIMEOUT))
                        .isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(() -> isolated.send(input(read.id(), "retry"), USER).block(TIMEOUT))
                        .isInstanceOf(IllegalStateException.class);
                denied = "task.read";
                assertThatThrownBy(() -> isolated.get(read, USER)).isInstanceOf(TaskNotFoundError.class);
            }
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void standaloneRunIsQueryableWithoutAGoal() {
        try (A2aAgent plain = new A2aAgent("plain", store, engine, null, null)) {
            Task result = plain.send(input(null, "single"), USER).block(TIMEOUT);
            assertThat(result.id()).isNotBlank();
            assertThat(A2aTaskMapper.binding(result)).isEqualTo(Target.none());
            assertThat(result.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
            assertThat(plain.get(new TaskQueryParams(result.id()), USER)).isEqualTo(result);
        }
    }

    private Task immediate(String id) {
        return agent.send(new MessageSendParams(input(null, id).message(),
                new MessageSendConfiguration(null, 0, null, true), null), USER).block(TIMEOUT);
    }

    private void closeGoal(String id) {
        var context = goals.read(id);
        context.setStatus(GoalStatus.CLOSED);
        context.setWaitReason(null);
        context.setCloseReason(GoalCloseReason.COMPLETED);
        context.setOutcome(GoalOutcome.ACHIEVED);
        goals.commit(context);
    }
}
