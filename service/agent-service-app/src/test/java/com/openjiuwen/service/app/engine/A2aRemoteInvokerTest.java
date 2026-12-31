/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.spec.engine.RemoteCall;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How the A2A invoker tells the outcomes of the A2A client to the engine, with and without a
 * callback address.
 *
 * @since 0.1.6
 */
class A2aRemoteInvokerTest {
    private static final TrustedSubject USER = new TrustedSubject("t", "u", "s", null);

    private final A2ARemoteAgentCardRegistry catalog = new A2ARemoteAgentCardRegistry();

    private final Caller caller = new Caller();

    private A2aRemoteInvoker invoker(String callbackUrl) {
        catalog.register("travel", AgentCard.builder().name("travel").description("travel").version("1.0")
                .provider(new AgentProvider("", "")).capabilities(new AgentCapabilities(true, true, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                .skills(List.of(AgentSkill.builder().id("travel").name("travel").description("travel")
                        .tags(List.of()).build())).securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://127.0.0.1/a2a", null, "1.0")))
                .url("http://127.0.0.1/a2a").preferredTransport("JSONRPC").additionalInterfaces(List.of()).build());
        return new A2aRemoteInvoker(caller, callbackUrl, catalog);
    }

    private static RemoteCall call(String operation) {
        return new RemoteCall("goal-1", "run-1", operation, "travel", Map.of("message", "book"), USER);
    }

    @Test
    void withCallback_remoteAnswersAtOnce_answerIsUsedNotTreatedAsAccepted() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        caller.answer = new RemoteCallOutcome("task-1", TaskState.TASK_STATE_COMPLETED, "COMPLETED", "booked", null,
                null, Map.of("leadOut", "hotel"));

        StepVerifier.create(invoker.invoke(call("op-1"))).assertNext(result -> {
            assertThat(result.outcome()).isEqualTo(RemoteOutcome.COMPLETED);
            assertThat(result.result()).isEqualTo("booked");
            assertThat(result.responseMetadata()).isEqualTo(Map.of("leadOut", "hotel"));
        }).verifyComplete();
    }

    @Test
    void withCallback_remoteFailsAtOnce_failureIsUsed() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        caller.answer = new RemoteCallOutcome("task-1", TaskState.TASK_STATE_FAILED, "FAILED", "sold out", null,
                null, Map.of("leadOut", "ignore"));

        StepVerifier.create(invoker.invoke(call("op-1"))).assertNext(result -> {
            assertThat(result.outcome()).isEqualTo(RemoteOutcome.FAILED);
            assertThat(result.result()).isEqualTo("sold out");
            assertThat(result.responseMetadata()).isEmpty();
        }).verifyComplete();
    }

    @Test
    void withCallback_remoteTookTheWork_resultIsAcceptedAndDeliveredLater() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        caller.answer = new RemoteCallOutcome("task-1", TaskState.TASK_STATE_INPUT_REQUIRED, "INPUT_REQUIRED", null,
                A2ARemoteAgentClient.CALLBACK_PENDING_PROMPT, null);
        AtomicInteger delivered = new AtomicInteger();
        invoker.bind(result -> {
            assertThat(result.responseMetadata()).isEqualTo(Map.of("leadOut", "taxi"));
            delivered.incrementAndGet();
            return true;
        });

        StepVerifier.create(invoker.invoke(call("op-1"))).assertNext(result -> {
            assertThat(result.outcome()).isEqualTo(RemoteOutcome.ACCEPTED);
            // The outcome says which task the remote agent opened, so that the callback is matched.
            Task completed = Task.builder().id("task-1").contextId("ctx").history(List.of())
                    .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED))
                    .metadata(Map.of(A2aPartContent.RESPONSE_METADATA, Map.of("leadOut", "taxi"),
                            "transport", "internal")).build();
            assertThat(invoker.accept(completed)).isTrue();
            assertThat(delivered.get()).isEqualTo(1);
        }).verifyComplete();
    }

    @Test
    void withCallback_remoteAsksARealQuestion_questionIsUsed() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        caller.answer = new RemoteCallOutcome("task-1", TaskState.TASK_STATE_INPUT_REQUIRED, "INPUT_REQUIRED", null,
                "确认这个价格吗？", null);

        StepVerifier.create(invoker.invoke(call("op-1"))).assertNext(result -> {
            assertThat(result.outcome()).isEqualTo(RemoteOutcome.INPUT_REQUIRED);
            assertThat(result.question()).isEqualTo("确认这个价格吗？");
        }).verifyComplete();
    }

    @Test
    void callbackOfAnUnknownTask_isNotClaimedAsHandled() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        invoker.bind(result -> true);

        assertThat(invoker.accept(task("task-unknown", TaskState.TASK_STATE_COMPLETED))).isFalse();
    }

    @Test
    void callbackTheEngineDoesNotTake_isNotClaimedAsHandled() {
        A2aRemoteInvoker invoker = invoker("http://127.0.0.1/callback");
        caller.answer = new RemoteCallOutcome("task-1", TaskState.TASK_STATE_INPUT_REQUIRED, "INPUT_REQUIRED", null,
                A2ARemoteAgentClient.CALLBACK_PENDING_PROMPT, null);
        invoker.bind(result -> false);
        StepVerifier.create(invoker.invoke(call("op-1"))).expectNextCount(1).verifyComplete();

        assertThat(invoker.accept(task("task-1", TaskState.TASK_STATE_COMPLETED))).isFalse();
    }

    private static Task task(String id, TaskState state) {
        return Task.builder().id(id).contextId("ctx").status(new TaskStatus(state)).history(List.of())
                .metadata(Map.of()).build();
    }

    /** A caller that answers with one fixed outcome. */
    private static final class Caller implements RemoteAgentCaller {
        private volatile RemoteCallOutcome answer;

        @Override
        public CompletableFuture<RemoteCallOutcome> callOutcome(
                com.openjiuwen.service.app.controller.a2a.client.RemoteCall call, EventObserver eventObserver) {
            return CompletableFuture.completedFuture(answer);
        }
    }
}
