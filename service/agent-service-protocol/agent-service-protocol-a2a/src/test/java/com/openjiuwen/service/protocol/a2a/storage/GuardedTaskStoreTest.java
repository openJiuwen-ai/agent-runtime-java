/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.storage;

import com.openjiuwen.service.protocol.a2a.sdk.A2aTaskMapper;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.server.tasks.TaskManager;
import org.a2aproject.sdk.spec.Event;
import org.a2aproject.sdk.spec.InvalidParamsError;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GuardedTaskStoreTest {
    private static final TrustedSubject OWNER = new TrustedSubject("t", "u", "s");
    private final InMemoryTaskStore raw = new InMemoryTaskStore();
    private final GuardedTaskStore guard = new GuardedTaskStore(raw, ignored -> { });

    @Test
    void inFlightWriteDrainsBeforeReplyGetsItsReservation() throws Exception {
        Task initial = waiting();
        TaskStatusUpdateEvent replacement = question("I8");
        CountDownLatch queued = new CountDownLatch(1);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() ->
                guard.deliver("T1", replacement, initial::equals, event -> queued.countDown()));
        assertThat(queued.await(2, TimeUnit.SECONDS)).isTrue();
        CountDownLatch trying = new CountDownLatch(1);
        CompletableFuture<Void> reply = CompletableFuture.runAsync(() -> {
            trying.countDown();
            try (var ignored = guard.reserve(initial, OWNER)) {
                throw new AssertionError("stale question accepted");
            }
        });
        assertThat(trying.await(2, TimeUnit.SECONDS)).isTrue();
        // Processor remains able to write while a reply waits. Never reserve first and wait for this save.
        process(replacement);
        writer.get(2, TimeUnit.SECONDS);
        assertThatThrownBy(() -> reply.get(2, TimeUnit.SECONDS)).hasCauseInstanceOf(InvalidParamsError.class);
        assertThat(A2aTaskMapper.binding(guard.get("T1")).interactionId()).isEqualTo("I8");
        assertThat(raw.get("T1").history()).hasSize(1);
        assertThat(raw.get("T1").history().get(0).role()).isEqualTo(Message.Role.ROLE_AGENT);
    }

    @Test
    void failedInitializationReleasesAndSuccessfulAppendDoesNotHoldAcrossExecution() {
        Task initial = waiting();
        assertThatThrownBy(() -> {
            try (var ignored = guard.reserve(initial, OWNER)) {
                throw new IllegalStateException("initialization failed");
            }
        }).hasMessage("initialization failed");
        try (var ignored = guard.reserve(initial, OWNER)) {
            Message answer = Message.builder().role(Message.Role.ROLE_USER).messageId("reply")
                    .parts(new TextPart("yes")).build();
            new TaskManager("T1", "C", guard, answer).updateWithMessage(answer, initial);
            TaskStatusUpdateEvent done = new TaskStatusUpdateEvent("T1",
                    new TaskStatus(TaskState.TASK_STATE_COMPLETED), "C", Map.of(A2aTaskMapper.RUNTIME, Map.of("goalId", "G")));
            guard.deliver("T1", done, task -> true, this::process);
            assertThat(guard.isTaskFinalized("T1")).isTrue();
            assertThat(guard.isTaskActive("T1")).isFalse();
            assertThat(raw.get("T1").history()).hasSize(2);
            assertThatThrownBy(() -> guard.save(initial, false)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> guard.deliver("T1", done, task -> true, this::process))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void placeholderDoesNotAcknowledgeAQuestion() {
        guard.claim("T1", OWNER);
        Task placeholder = Task.builder().id("T1").contextId("C")
                .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED)).build();
        assertThatThrownBy(() -> guard.deliver("T1", question("I7"), task -> true, event -> {
            guard.save(placeholder, false);
            guard.onEventProcessed("T1", event);
        })).hasMessageContaining("did not persist");
        assertThat(guard.get("T1")).isEqualTo(placeholder);
    }

    private Task waiting() {
        guard.claim("T1", OWNER);
        guard.deliver("T1", question("I7"), task -> task == null, this::process);
        guard.finishSend("T1");
        return raw.get("T1");
    }

    private TaskStatusUpdateEvent question(String id) {
        Message question = Message.builder().role(Message.Role.ROLE_AGENT).messageId(id)
                .parts(new TextPart("question " + id)).build();
        return new TaskStatusUpdateEvent("T1", new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, question, null),
                "C", Map.of(A2aTaskMapper.RUNTIME, Map.of("goalId", "G", "interactionId", id)));
    }

    private void process(Event event) {
        try {
            new TaskManager("T1", "C", guard, null).process(event, false);
            guard.onEventProcessed("T1", event);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }
}
