/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests for the app-internal admission runtime and context binding.
 */
class DefaultTaskAdmissionRuntimeTest {
    private static ServerCallContext callContext() {
        Map<String, Object> state = new HashMap<>();
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, state, Set.of());
    }

    private static DefaultTaskAdmissionRuntime runtime(AtomicInteger releases, AtomicInteger acquires) {
        return new DefaultTaskAdmissionRuntime(() -> {
            acquires.incrementAndGet();
            return true;
        }, releases::incrementAndGet, null);
    }

    @Test
    void bindsRequestTicketAndSignalAndTransfersOwnership() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);

        assertThat(runtime.bindRequestExecution(Optional.of(poll),
                new TaskAdmissionHandoff.ExecutionContext(ctx), signal, true)).isTrue();
        assertThat(poll.closeIfCurrent()).isFalse();

        ExecutionTicket execution = runtime.takeExecutionTicket(ctx).orElseThrow();
        assertThat(runtime.takeExecutionTicket(ctx)).isEmpty();
        assertThat(runtime.takeExecutionSignal(ctx)).containsSame(signal);
        assertThat(runtime.takeExecutionSignal(ctx)).isEmpty();

        assertThat(execution.abandonBeforeStart()).isTrue();
        assertThat(releases).hasValue(1);
    }

    @Test
    void quotaGatedRequestWithoutTicketFailsBinding() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        ServerCallContext ctx = callContext();

        assertThat(runtime.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(ctx), mock(RequestExecutionSignal.class), true)).isFalse();
        assertThat(runtime.takeExecutionSignal(ctx)).isEmpty();
        assertThat(releases).hasValue(0);
    }

    @Test
    void unlimitedRequestWithoutTicketBindsOnlySignal() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        ServerCallContext ctx = callContext();
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);

        assertThat(runtime.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(ctx), signal, false)).isTrue();
        assertThat(runtime.takeExecutionTicket(ctx)).isEmpty();
        assertThat(runtime.takeExecutionSignal(ctx)).containsSame(signal);
        assertThat(releases).hasValue(0);
    }

    @Test
    void contextConflictRejectsSecondBindingAndKeepsSecondTicketOpen() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        PollTicket first = runtime.acquirePollTicket().orElseThrow();
        PollTicket second = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        TaskAdmissionHandoff.ExecutionContext context = new TaskAdmissionHandoff.ExecutionContext(ctx);

        assertThat(runtime.bindRequestExecution(Optional.of(first), context,
                mock(RequestExecutionSignal.class), true)).isTrue();
        assertThat(runtime.bindRequestExecution(Optional.of(second), context,
                mock(RequestExecutionSignal.class), true)).isFalse();
        assertThat(second.closeIfCurrent()).isTrue();
        assertThat(releases).hasValue(1);
    }

    @Test
    void recoveryBindingStoresExecutionTicketWithoutSignal() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();

        Optional<ExecutionTicket> execution = runtime.bindRecoveryExecution(poll,
                new TaskAdmissionRuntime.RecoveryContext(ctx, "parent", "batch", "round", "claim"));
        assertThat(execution).isPresent();
        assertThat(poll.closeIfCurrent()).isFalse();
        assertThat(runtime.takeExecutionTicket(ctx)).contains(execution.orElseThrow());
        assertThat(runtime.takeExecutionSignal(ctx)).isEmpty();
        assertThat(runtime.bindRecoveryExecution(null,
                new TaskAdmissionRuntime.RecoveryContext(ctx, "parent", "batch", "round", "claim"))).isEmpty();
    }

    @Test
    void takeoverAdoptsTicketAndDelegatesLeaseHandle() {
        AtomicInteger releases = new AtomicInteger();
        AtomicInteger completed = new AtomicInteger();
        AtomicInteger releasedBeforeStart = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = new DefaultTaskAdmissionRuntime(() -> true, releases::incrementAndGet,
                (taskId, conversationId, listener) -> Optional.of(new DefaultTaskAdmissionRuntime.LeaseHandle() {
                    @Override
                    public void completeRound() {
                        completed.incrementAndGet();
                    }

                    @Override
                    public void releaseBeforeStart() {
                        releasedBeforeStart.incrementAndGet();
                    }
                }));
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        runtime.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(ctx),
                mock(RequestExecutionSignal.class), true);
        ExecutionTicket execution = runtime.takeExecutionTicket(ctx).orElseThrow();
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);

        Optional<TaskAdmissionRuntime.ExecutionAdmission> admission = runtime.takeover(execution,
                new TaskAdmissionRuntime.ExecutionIdentity("t-1", "conv-1", "attempt-1"), listener);

        assertThat(admission).isPresent();
        assertThat(admission.orElseThrow().taskId()).isEqualTo("t-1");
        assertThat(admission.orElseThrow().conversationId()).isEqualTo("conv-1");
        assertThat(admission.orElseThrow().attemptId()).isEqualTo("attempt-1");
        assertThat(execution.abandonBeforeStart()).isFalse();
        assertThat(runtime.takeover(execution,
                new TaskAdmissionRuntime.ExecutionIdentity("t-1", "conv-1", "attempt-1"), listener)).isEmpty();
        admission.orElseThrow().completeRound();
        admission.orElseThrow().releaseBeforeStart();
        assertThat(completed).hasValue(1);
        assertThat(releasedBeforeStart).hasValue(1);
        assertThat(releases).hasValue(0);
    }

    @Test
    void takeoverFailsWhenLeaseRegistrationReturnsEmptyAndKeepsTicketAbandonable() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = new DefaultTaskAdmissionRuntime(() -> true, releases::incrementAndGet,
                (taskId, conversationId, listener) -> Optional.empty());
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        runtime.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(ctx),
                mock(RequestExecutionSignal.class), true);
        ExecutionTicket execution = runtime.takeExecutionTicket(ctx).orElseThrow();

        assertThat(runtime.takeover(execution,
                new TaskAdmissionRuntime.ExecutionIdentity("t-1", "conv-1", "attempt-1"),
                mock(TaskAdmissionListener.class))).isEmpty();
        assertThat(execution.abandonBeforeStart()).isTrue();
        assertThat(releases).hasValue(1);
    }

    @Test
    void abandonUnstartedRequestRemovesTicketAndReleasesOnce() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        TaskAdmissionHandoff.ExecutionContext context = new TaskAdmissionHandoff.ExecutionContext(ctx);
        runtime.bindRequestExecution(Optional.of(poll), context, mock(RequestExecutionSignal.class), true);

        assertThat(runtime.abandonUnstartedRequest(context)).isTrue();
        assertThat(releases).hasValue(1);
        assertThat(runtime.abandonUnstartedRequest(context)).isFalse();
        assertThat(releases).hasValue(1);
        assertThat(runtime.takeExecutionTicket(ctx)).isEmpty();
        assertThat(runtime.takeExecutionSignal(ctx)).isEmpty();
    }

    @Test
    void abandonUnstartedRequestIsNoOpAfterExecutorConsumedTicket() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        PollTicket poll = runtime.acquirePollTicket().orElseThrow();
        ServerCallContext ctx = callContext();
        TaskAdmissionHandoff.ExecutionContext context = new TaskAdmissionHandoff.ExecutionContext(ctx);
        runtime.bindRequestExecution(Optional.of(poll), context, mock(RequestExecutionSignal.class), true);
        ExecutionTicket execution = runtime.takeExecutionTicket(ctx).orElseThrow();

        assertThat(runtime.abandonUnstartedRequest(context)).isFalse();
        assertThat(releases).hasValue(0);
        assertThat(execution.abandonBeforeStart()).isTrue();
        assertThat(releases).hasValue(1);
    }

    @Test
    void unknownOrMissingContextIsHandledDefensively() {
        AtomicInteger releases = new AtomicInteger();
        DefaultTaskAdmissionRuntime runtime = runtime(releases, new AtomicInteger());
        assertThat(runtime.takeExecutionTicket(null)).isEmpty();
        assertThat(runtime.takeExecutionSignal(null)).isEmpty();
        assertThat(runtime.bindRecoveryExecution(null, null)).isEmpty();
        assertThat(runtime.bindRequestExecution(Optional.empty(), null, mock(RequestExecutionSignal.class), false))
                .isFalse();
        assertThat(runtime.acquirePollTicket()).isPresent();
    }

    @Test
    void fullGateAcquisitionFailureReturnsEmpty() {
        DefaultTaskAdmissionRuntime runtime = new DefaultTaskAdmissionRuntime(() -> false, () -> {
        }, (taskId, conversationId, listener) -> {
            throw new AssertionError("lease must not be registered");
        });
        assertThat(runtime.acquirePollTicket()).isEmpty();
    }
}
