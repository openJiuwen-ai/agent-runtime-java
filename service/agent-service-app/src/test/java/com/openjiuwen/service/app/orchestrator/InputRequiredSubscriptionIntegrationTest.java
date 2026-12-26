/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.controller.a2a.A2AInMemoryQueueManager;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncInputRequired;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.requesthandlers.DefaultRequestHandler;
import org.a2aproject.sdk.server.requesthandlers.RequestHandler;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationConfigStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskIdParams;
import org.a2aproject.sdk.spec.TaskQueryParams;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.a2aproject.sdk.spec.UnsupportedOperationError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Integration tests for publishing parent input-required status updates through the SDK
 * main queue and event-bus processor to active {@code SubscribeToTask} subscriptions.
 *
 * @since 0.1.6
 */
@Timeout(30)
class InputRequiredSubscriptionIntegrationTest {
    private static final String SHADOW_PREFIX = "shadow:test-agent:";

    private static final String PARENT_TASK_ID = "parent-input-subscription";

    private InMemoryTaskStore store;

    private MainEventBus bus;

    private A2AInMemoryQueueManager queues;

    private ThreadPoolExecutor processors;

    private ThreadPoolExecutor workers;

    private ThreadPoolExecutor consumers;

    private RequestHandler handler;

    private A2ATaskContinuation continuation;

    private RemoteInvocationBatchCoordinator coordinator;

    private RemoteAgentCaller client;

    private List<ServeRequest> continuations;

    private final List<String> subscribedTaskIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        store = new InMemoryTaskStore();
        bus = new MainEventBus();
        queues = new A2AInMemoryQueueManager(store, bus);
        MainEventBusProcessor processor = A2AAutoConfiguration.createEventProcessor(bus, store,
                mock(PushNotificationSender.class), queues, null);
        processors = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1));
        processors.submit(processor);
        workers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32));
        consumers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32));
        handler = DefaultRequestHandler.create(mock(AgentExecutor.class), store, queues,
                mock(PushNotificationConfigStore.class), processor, workers, consumers);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        continuation = new A2ATaskContinuation(store, queues, provider, Runnable::run);
        client = mock(RemoteAgentCaller.class);
        when(client.callOutcome(any(), any())).thenAnswer(invocation -> {
            RemoteCall call = invocation.getArgument(0);
            String correlationId = String.valueOf(call.metadata().get("runtime.a2a.correlationId"));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("runtime.deadlineMillisEpoch", System.currentTimeMillis() + 60_000L);
            metadata.put("runtime.a2a.correlationId", correlationId);
            return CompletableFuture.completedFuture(new RemoteCallOutcome(null, TaskState.TASK_STATE_SUBMITTED,
                    RemoteCallOutcome.DELEGATION_PENDING_CATEGORY, null, null, null, metadata));
        });
        continuations = Collections.synchronizedList(new ArrayList<>());
        coordinator = new RemoteInvocationBatchCoordinator(store, client, "test-agent", 3, 10, 30,
                continuations::add, null, null, continuation::publishParentInputRequired);
        coordinator.enableAsyncDelegation(true);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        for (String taskId : subscribedTaskIds) {
            EventQueue main = queues.get(taskId);
            Task task = store.get(taskId);
            if (main == null || main.isClosed() || task == null || task.status() == null
                    || task.status().state() == null || task.status().state().isFinal()) {
                continue;
            }
            try {
                RequestContext context = new RequestContext.Builder().setTaskId(taskId)
                        .setContextId(task.contextId()).setTask(task).build();
                new AgentEmitter(context, main).complete(Message.builder().role(Message.Role.ROLE_AGENT)
                        .parts(new TextPart("teardown")).build());
            } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                    | TaskStoreException ignored) {
                // Best-effort terminal event so subscription consumers stop polling.
            }
        }
        continuation.shutdown();
        workers.shutdown();
        consumers.shutdown();
        assertThat(consumers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        processors.shutdownNow();
        assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        assertThat(processors.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void projectPendingInputPublishesInputRequiredToExistingSubscription() throws Exception {
        String parentTaskId = PARENT_TASK_ID;
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParent(parentTaskId, TaskState.TASK_STATE_INPUT_REQUIRED, waitingMessage(batchId));
        retainWaitingMainQueue(parentTaskId);
        EventCollector collector = subscribe(parentTaskId);
        assertThat(collector.poll(5_000L)).isInstanceOf(Task.class);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        TaskStatusUpdateEvent event = awaitStatusEvent(collector, TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(event.taskId()).isEqualTo(parentTaskId);
        assertThat(event.status().message()).isNotNull();
        assertThat(event.status().message().parts()).singleElement()
                .isInstanceOfSatisfying(TextPart.class, part -> assertThat(part.text()).isEqualTo("need details"));
        Map<String, Object> metadata = event.status().message().metadata();
        assertThat(metadata).containsEntry("batchId", batchId);
        Map<String, Object> interrupt = (Map<String, Object>) metadata.get("_interrupt");
        assertThat(interrupt).containsEntry("state", "input_required")
                .containsEntry("batchId", batchId)
                .containsEntry("message", "need details");
        assertThat(collector.poll(300L)).isNull();
        collector.cancel();

        Task stored = store.get(parentTaskId);
        assertThat(stored.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(stored.metadata()).containsEntry("businessKey", "kept");
        assertThat(stored.artifacts()).extracting(Artifact::artifactId).containsExactly("artifact-1");
        assertThat(stored.history()).extracting(Message::messageId).contains("user-1");
        assertThat(A2aPartContent.extract(stored.status().message().parts())).isEqualTo("need details");
    }

    @Test
    @SuppressWarnings("unchecked")
    void prepareAdvanceEarlyReturnPublishesOnceBeforeResumedRoundEvents() throws Exception {
        String parentTaskId = "parent-prepare-advance";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String roundToken = String.valueOf(snapshot.get("executionRoundId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParent(parentTaskId, TaskState.TASK_STATE_WORKING, null);
        retainWaitingMainQueue(parentTaskId);
        EventCollector collector = subscribe(parentTaskId);
        assertThat(collector.poll(5_000L)).isInstanceOf(Task.class);

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);
        assertThat(collector.poll(300L)).isNull();

        saveParent(parentTaskId, TaskState.TASK_STATE_INPUT_REQUIRED, waitingMessage(batchId));
        assertThat(coordinator.markWaitingPersisted(parentTaskId, batchId, roundToken)).isTrue();
        assertThat(coordinator.markRoundExited(parentTaskId, batchId, roundToken)).isTrue();

        TaskStatusUpdateEvent inputEvent = awaitStatusEvent(collector, TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(inputEvent.status().message().parts()).singleElement()
                .isInstanceOfSatisfying(TextPart.class, part -> assertThat(part.text()).isEqualTo("need details"));
        Map<String, Object> interrupt = (Map<String, Object>) inputEvent.status().message().metadata()
                .get("_interrupt");
        assertThat(interrupt).containsEntry("state", "input_required").containsEntry("batchId", batchId);
        assertThat(collector.poll(300L)).isNull();
        assertThat(continuations).isEmpty();

        EventQueue mainQueue = queues.get(parentTaskId);
        assertThat(mainQueue).isNotNull();
        Task current = store.get(parentTaskId);
        RequestContext context = new RequestContext.Builder().setTaskId(parentTaskId)
                .setContextId(current.contextId()).setTask(current).build();
        AgentEmitter emitter = new AgentEmitter(context, mainQueue);
        emitter.startWork(Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("resumed"))
                .metadata(Map.of("batchId", batchId)).build());
        emitter.complete(Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("done"))
                .metadata(Map.of("batchId", batchId)).build());

        List<TaskState> states = new ArrayList<>();
        states.add(inputEvent.status().state());
        while (states.size() < 3) {
            StreamingEventKind next = collector.poll(5_000L);
            assertThat(next).isNotNull();
            if (next instanceof TaskStatusUpdateEvent statusEvent) {
                states.add(statusEvent.status().state());
            }
        }
        assertThat(states).containsExactly(TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_WORKING,
                TaskState.TASK_STATE_COMPLETED);
        collector.cancel();
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingMainQueuePersistsInputRequiredWithoutSubscriber() {
        String parentTaskId = "parent-no-queue";
        coordinator.execute(batch("call-a"), request(parentTaskId), mock(QueryStreamObserver.class)).join();
        Map<String, Object> snapshot = shadowSnapshot(parentTaskId);
        String batchId = String.valueOf(snapshot.get("batchId"));
        String correlationId = String.valueOf(shadowMember(parentTaskId, 0).get("correlationId"));
        saveParent(parentTaskId, TaskState.TASK_STATE_INPUT_REQUIRED, waitingMessage(batchId));
        assertThat(queues.get(parentTaskId)).isNull();

        assertThat(coordinator.onInputRequired(new AsyncInputRequired(correlationId,
                inputTask("remote-a", "need details")))).isEqualTo(AsyncDelegationReceipt.PERSISTED);

        EventQueue main = queues.get(parentTaskId);
        assertThat(main).isNotNull();
        assertThat(main.isClosed()).isFalse();
        assertThat(queues.getActiveChildQueueCount(parentTaskId)).isZero();
        Task parent = store.get(parentTaskId);
        assertThat(parent.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(A2aPartContent.extract(parent.status().message().parts())).isEqualTo("need details");
        assertThat(parent.metadata()).containsEntry("businessKey", "kept");
        assertThat(parent.artifacts()).extracting(Artifact::artifactId).containsExactly("artifact-1");
        assertThat(parent.history()).extracting(Message::messageId).contains("user-1");
        Map<String, Object> metadata = parent.status().message().metadata();
        assertThat(metadata).containsEntry("batchId", batchId);
        Map<String, Object> interrupt = (Map<String, Object>) metadata.get("_interrupt");
        assertThat(interrupt).containsEntry("state", "input_required")
                .containsEntry("batchId", batchId)
                .containsEntry("message", "need details");
        Task queried = handler.onGetTask(new TaskQueryParams(parentTaskId), context());
        assertThat(queried.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(A2aPartContent.extract(queried.status().message().parts())).isEqualTo("need details");
        assertThat(queried.status().message().metadata()).containsEntry("batchId", batchId);
        assertThat(continuations).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void closedMainQueueStillPersistsProjectedInputRequiredStatus() {
        String taskId = "parent-closed-queue";
        Task parent = Task.builder().id(taskId).contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build();
        store.save(parent, true);
        EventQueue child = queues.createOrTap(taskId);
        EventQueue main = queues.get(taskId);
        assertThat(main).isNotNull();
        child.close(false, false);
        main.close();
        assertThat(main.isClosed()).isTrue();
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("need details"))
                .metadata(Map.of("batchId", "batch-1")).build();

        assertThat(continuation.publishParentInputRequired(parent, message)).isTrue();

        assertThat(queues.get(taskId)).isSameAs(main);
        Task stored = store.get(taskId);
        assertThat(stored.status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
        assertThat(A2aPartContent.extract(stored.status().message().parts())).isEqualTo("need details");
        assertThat(stored.status().message().metadata()).containsEntry("batchId", "batch-1");
    }

    @Test
    void terminalTaskSubscribeRejectedAndGetTaskReturnsResult() {
        Task completed = Task.builder().id("terminal-task").contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_COMPLETED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("final answer")).build(),
                        null))
                .build();
        store.save(completed, true);

        assertThatThrownBy(() -> handler.onSubscribeToTask(new TaskIdParams("terminal-task"), context()))
                .isInstanceOf(UnsupportedOperationError.class);
        Task queried = handler.onGetTask(new TaskQueryParams("terminal-task"), context());
        assertThat(queried.id()).isEqualTo("terminal-task");
        assertThat(queried.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);
        assertThat(A2aPartContent.extract(queried.status().message().parts())).isEqualTo("final answer");
    }

    private void retainWaitingMainQueue(String parentTaskId) {
        EventQueue initialChild = queues.createOrTap(parentTaskId);
        initialChild.close(false, false);
        EventQueue main = queues.get(parentTaskId);
        assertThat(main).isNotNull();
        assertThat(main.isClosed()).isFalse();
    }

    private EventCollector subscribe(String taskId) {
        subscribedTaskIds.add(taskId);
        Flow.Publisher<StreamingEventKind> publisher = handler.onSubscribeToTask(new TaskIdParams(taskId), context());
        EventCollector collector = new EventCollector();
        publisher.subscribe(collector);
        return collector;
    }

    private static TaskStatusUpdateEvent awaitStatusEvent(EventCollector collector, TaskState expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            StreamingEventKind event = collector.poll(200L);
            if (event instanceof TaskStatusUpdateEvent statusEvent && statusEvent.status().state() == expected) {
                return statusEvent;
            }
            if (collector.error != null) {
                throw new AssertionError("subscription failed", collector.error);
            }
        }
        throw new AssertionError("Timed out waiting for status " + expected);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shadowSnapshot(String parentTaskId) {
        Task shadow = store.get(SHADOW_PREFIX + parentTaskId);
        assertThat(shadow).isNotNull();
        return (Map<String, Object>) shadow.metadata().get("_remote_batch");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> shadowMember(String parentTaskId, int index) {
        List<Map<String, Object>> members = (List<Map<String, Object>>) shadowSnapshot(parentTaskId).get("members");
        return members.get(index);
    }

    private void saveParent(String parentTaskId, TaskState state, Message message) {
        Task task = Task.builder().id(parentTaskId).contextId("conversation-1")
                .status(new TaskStatus(state, message, null))
                .metadata(Map.of("businessKey", "kept"))
                .artifacts(List.of(Artifact.builder().artifactId("artifact-1").parts(new TextPart("artifact")).build()))
                .history(List.of(Message.builder().messageId("user-1").role(Message.Role.ROLE_USER)
                        .parts(new TextPart("question")).build()))
                .build();
        store.save(task, true);
    }

    private static Message waitingMessage(String batchId) {
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("type", "__interaction__");
        interrupt.put("state", "waiting_remote");
        interrupt.put("batchId", batchId);
        interrupt.put("message", "Remote agent is still running");
        return Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                .metadata(Map.of("_interrupt", interrupt, "batchId", batchId)).build();
    }

    private static Task inputTask(String taskId, String prompt) {
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt)).build();
        return Task.builder().id(taskId).contextId("context-" + taskId)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, null)).build();
    }

    private static ServeRequest request(String parentTaskId) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conversation-1");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("runtime.parentTaskId", parentTaskId);
        request.setMetadata(metadata);
        return request;
    }

    private static Map<String, Object> batch(String... toolCallIds) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int index = 0; index < toolCallIds.length; index++) {
            String id = toolCallIds[index];
            items.add(Map.of("index", index, "toolCallId", id, "toolName", "tool-" + id,
                    "message", "message-" + id,
                    "context", Map.of("_interrupt_kind", "a2a_delegate", "agentName", "agent-" + id)));
        }
        return Map.of("items", items);
    }

    private static ServerCallContext context() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, new ConcurrentHashMap<>(), Set.of());
    }

    private static final class EventCollector implements Flow.Subscriber<StreamingEventKind> {
        private final BlockingQueue<StreamingEventKind> events = new LinkedBlockingQueue<>();

        private volatile Flow.Subscription subscription;

        private volatile Throwable error;

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(StreamingEventKind item) {
            events.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
        }

        @Override
        public void onComplete() {
        }

        StreamingEventKind poll(long timeoutMs) throws InterruptedException {
            return events.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        void cancel() {
            Flow.Subscription current = subscription;
            if (current != null) {
                current.cancel();
            }
        }
    }
}
