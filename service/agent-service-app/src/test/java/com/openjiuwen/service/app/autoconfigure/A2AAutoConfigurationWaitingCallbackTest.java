/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.controller.a2a.A2AInMemoryQueueManager;
import com.openjiuwen.service.app.controller.a2a.A2AAgentExecutor;
import com.openjiuwen.service.app.controller.a2a.A2ATaskContinuation;

import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.a2aproject.sdk.server.events.MainEventBusProcessor;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.PushNotificationSender;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Tests for the bean-path main event bus processor callback wiring (R-TEST-2).
 *
 * @since 0.1.6
 */
class A2AAutoConfigurationWaitingCallbackTest {
    @Test
    void beanMainEventBusProcessorInvokesWaitingEventProcessedCallback() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        A2AInMemoryQueueManager queues = new A2AInMemoryQueueManager(store, bus);
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        when(executor.onWaitingEventProcessed(any(), any())).thenReturn(true);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2AAutoConfiguration config = new A2AAutoConfiguration();
        ReflectionTestUtils.setField(config, "agentExecutorProvider", provider);
        MainEventBusProcessor processor = config.a2aMainEventBusProcessor(bus, store,
                mock(PushNotificationSender.class), queues, null);
        ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        workers.submit(processor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store, queues, provider, Runnable::run);
        try {
            String taskId = "parent-bean-wait";
            Task task = saveWaitingTask(store, taskId);
            retainWaitingMainQueue(queues, taskId);

            continuation.publishParentInputRequired(task, waitingMessage());

            verify(executor, timeout(5_000L)).onWaitingEventProcessed(eq(taskId), any(TaskStatusUpdateEvent.class));
        } finally {
            continuation.shutdown();
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void legacyCreateEventProcessorWithoutExecutorSkipsCallback() throws Exception {
        InMemoryTaskStore store = new InMemoryTaskStore();
        MainEventBus bus = new MainEventBus();
        A2AInMemoryQueueManager queues = new A2AInMemoryQueueManager(store, bus);
        A2AAgentExecutor executor = mock(A2AAgentExecutor.class);
        MainEventBusProcessor processor = A2AAutoConfiguration.createEventProcessor(bus, store,
                mock(PushNotificationSender.class), queues, null);
        ThreadPoolExecutor workers = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        workers.submit(processor);
        @SuppressWarnings("unchecked")
        ObjectProvider<A2AAgentExecutor> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(executor);
        A2ATaskContinuation continuation = new A2ATaskContinuation(store, queues, provider, Runnable::run);
        try {
            String taskId = "parent-legacy-wait";
            Task task = saveWaitingTask(store, taskId);
            retainWaitingMainQueue(queues, taskId);

            continuation.publishParentInputRequired(task, waitingMessage());
            awaitTaskMessage(store, taskId, "need details", 5_000L);

            assertThat(store.get(taskId).status().state()).isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
            verify(executor, never()).onWaitingEventProcessed(any(), any());
        } finally {
            continuation.shutdown();
            workers.shutdownNow();
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    private static Task saveWaitingTask(InMemoryTaskStore store, String taskId) {
        Task task = Task.builder().id(taskId).contextId("conversation-1")
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED,
                        Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("waiting"))
                                .metadata(Map.of("batchId", "batch-1")).build(),
                        null))
                .build();
        store.save(task, true);
        return task;
    }

    private static Message waitingMessage() {
        return Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart("need details"))
                .metadata(Map.of("batchId", "batch-1")).build();
    }

    private static void retainWaitingMainQueue(A2AInMemoryQueueManager queues, String taskId) {
        EventQueue initialChild = queues.createOrTap(taskId);
        initialChild.close(false, false);
        EventQueue main = queues.get(taskId);
        assertThat(main).isNotNull();
        assertThat(main.isClosed()).isFalse();
    }

    private static void awaitTaskMessage(InMemoryTaskStore store, String taskId, String expectedText,
            long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            Task current = store.get(taskId);
            if (current != null && current.status() != null && current.status().message() != null
                    && current.status().message().parts() != null
                    && current.status().message().parts().stream()
                            .anyMatch(part -> part instanceof TextPart text && expectedText.equals(text.text()))) {
                return;
            }
            try {
                TimeUnit.MILLISECONDS.sleep(10);
            } catch (InterruptedException interrupted) {
                return;
            }
        }
    }
}
