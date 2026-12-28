/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.QuotaReleaseSignal;
import com.openjiuwen.service.app.concurrency.RequestExecutionSignal;
import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
import com.openjiuwen.service.app.concurrency.TaskAdmissionRuntime;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;

import org.a2aproject.sdk.server.ServerCallContext;
import org.a2aproject.sdk.server.auth.UnauthenticatedUser;
import org.a2aproject.sdk.server.events.MainEventBus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * FEAT-163 handoff/release tests for {@link AdmissionReleaseCoordinator}.
 */
class AdmissionReleaseCoordinatorHandoffTest {
    private static TaskAdmissionGate gate(int limit, boolean tryAcquire) {
        TaskAdmissionGate gate = mock(TaskAdmissionGate.class);
        when(gate.limit()).thenReturn(limit);
        when(gate.tryAcquire()).thenReturn(tryAcquire);
        when(gate.currentCount()).thenReturn(0);
        return gate;
    }

    private static A2AProperties properties(String mode) {
        A2AProperties properties = new A2AProperties();
        properties.getDelegation().setMode(mode);
        return properties;
    }

    private static ServerCallContext callContext() {
        return new ServerCallContext(UnauthenticatedUser.INSTANCE, new ConcurrentHashMap<>(), Set.of());
    }

    @Test
    void isEnabledUsesLimitAndDelegationMode() {
        TaskAdmissionGate gate = gate(1, true);
        AdmissionReleaseCoordinator sync = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null);
        assertThat(sync.isEnabled(TaskAdmissionHandoff.Scope.REQUEST)).isTrue();
        assertThat(sync.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).isFalse();
        assertThat(sync.isEnabled(null)).isFalse();

        AdmissionReleaseCoordinator async = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("async"), null);
        assertThat(async.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).isTrue();

        AdmissionReleaseCoordinator unlimited = new AdmissionReleaseCoordinator(gate(-1, true),
                mock(MainEventBus.class), null, properties("async"), null);
        assertThat(unlimited.isEnabled(TaskAdmissionHandoff.Scope.REQUEST)).isFalse();
        assertThat(unlimited.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)).isFalse();

        AdmissionReleaseCoordinator zero = new AdmissionReleaseCoordinator(gate(0, false), mock(MainEventBus.class),
                null, properties("sync"), null);
        assertThat(zero.isEnabled(TaskAdmissionHandoff.Scope.REQUEST)).isTrue();

        AdmissionReleaseCoordinator noGate = new AdmissionReleaseCoordinator(null, mock(MainEventBus.class), null,
                properties("async"), null);
        assertThat(noGate.isEnabled(TaskAdmissionHandoff.Scope.REQUEST)).isFalse();
    }

    @Test
    void pollTicketCloseReturnsCountWithoutReleaseGenerationOrSignal() {
        TaskAdmissionGate gate = gate(1, true);
        AtomicInteger signals = new AtomicInteger();
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(signals::incrementAndGet));

        PollTicket ticket = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        assertThat(ticket.closeIfCurrent()).isTrue();
        verify(gate).tryAcquire();
        verify(gate).release();
        assertThat(coordinator.releaseGeneration()).isZero();
        assertThat(signals).hasValue(0);
        assertThat(ticket.closeIfCurrent()).isFalse();
        verify(gate, times(1)).release();
    }

    @Test
    void fullGateReturnsEmptyPollTicket() {
        TaskAdmissionGate gate = gate(1, false);
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null);
        assertThat(coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST)).isEmpty();
        verify(gate).tryAcquire();
    }

    @Test
    void compensatingReleaseAdvancesGenerationAndNotifiesSignalsWithIsolation() {
        TaskAdmissionGate gate = gate(1, true);
        AtomicInteger secondSignal = new AtomicInteger();
        QuotaReleaseSignal failing = () -> {
            throw new IllegalStateException("signal failure");
        };
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(failing, secondSignal::incrementAndGet));

        coordinator.release();

        verify(gate).release();
        assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
        assertThat(secondSignal).hasValue(1);
    }

    @Test
    void bindRequestExecutionRequiresTicketForGatedRequestAndAllowsUnlimitedSignalOnly() {
        TaskAdmissionGate gated = gate(1, true);
        AdmissionReleaseCoordinator gatedCoordinator = new AdmissionReleaseCoordinator(gated,
                mock(MainEventBus.class), null, properties("sync"), null);
        ServerCallContext ctx = callContext();
        assertThat(gatedCoordinator.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(ctx), mock(RequestExecutionSignal.class))).isFalse();
        assertThat(gatedCoordinator.taskAdmissionRuntime().takeExecutionSignal(ctx)).isEmpty();

        TaskAdmissionGate unlimited = gate(-1, true);
        AdmissionReleaseCoordinator unlimitedCoordinator = new AdmissionReleaseCoordinator(unlimited,
                mock(MainEventBus.class), null, properties("sync"), null);
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        assertThat(unlimitedCoordinator.bindRequestExecution(Optional.empty(),
                new TaskAdmissionHandoff.ExecutionContext(ctx), signal)).isTrue();
        assertThat(unlimitedCoordinator.taskAdmissionRuntime().takeExecutionSignal(ctx)).containsSame(signal);
    }

    @Test
    void takeoverAndConsequenceLandingReleaseLeaseAndAdvanceGeneration() {
        TaskAdmissionGate gate = gate(1, true);
        AtomicInteger signals = new AtomicInteger();
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(signals::incrementAndGet));
        ServerCallContext ctx = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        RequestExecutionSignal signal = mock(RequestExecutionSignal.class);
        assertThat(coordinator.bindRequestExecution(Optional.of(poll),
                new TaskAdmissionHandoff.ExecutionContext(ctx), signal)).isTrue();
        assertThat(poll.closeIfCurrent()).isFalse();

        TaskAdmissionRuntime runtime = coordinator.taskAdmissionRuntime();
        assertThat(runtime.takeExecutionSignal(ctx)).containsSame(signal);
        var execution = runtime.takeExecutionTicket(ctx).orElseThrow();
        var admission = runtime.takeover(execution,
                new TaskAdmissionRuntime.ExecutionIdentity("t-1", "conv-1", "attempt-1"), listener).orElseThrow();
        assertThat(execution.abandonBeforeStart()).isFalse();

        admission.completeRound();
        coordinator.consequenceLanded("t-1");

        verify(gate, times(1)).release();
        verify(listener).onReleased("t-1", "conv-1");
        assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
        assertThat(signals).hasValue(1);
    }


    @Test
    void releaseBeforeStartReleasesLeaseAndAdvancesGeneration() {
        TaskAdmissionGate gate = gate(1, true);
        AtomicInteger signals = new AtomicInteger();
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(signals::incrementAndGet));
        ServerCallContext ctx = callContext();
        PollTicket poll = coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.REQUEST).orElseThrow();
        coordinator.bindRequestExecution(Optional.of(poll), new TaskAdmissionHandoff.ExecutionContext(ctx),
                mock(RequestExecutionSignal.class));
        TaskAdmissionRuntime runtime = coordinator.taskAdmissionRuntime();
        var execution = runtime.takeExecutionTicket(ctx).orElseThrow();
        var admission = runtime.takeover(execution,
                new TaskAdmissionRuntime.ExecutionIdentity("t-1", "conv-1", "attempt-1"), listener).orElseThrow();

        admission.releaseBeforeStart();

        verify(gate, times(1)).release();
        verify(listener).onReleased("t-1", "conv-1");
        assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
        assertThat(signals).hasValue(1);
    }

    @Test
    void listenerFailureDoesNotBlockSignalOrQuotaRelease() {
        TaskAdmissionGate gate = gate(1, true);
        AtomicInteger signals = new AtomicInteger();
        TaskAdmissionListener listener = mock(TaskAdmissionListener.class);
        org.mockito.Mockito.doThrow(new IllegalStateException("listener failure")).when(listener)
                .onReleased(any(), any());
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(signals::incrementAndGet));
        coordinator.register("t-1", "conv-1", listener);

        coordinator.consequenceLanded("t-1");

        verify(gate).release();
        verify(listener).onReleased("t-1", "conv-1");
        assertThat(coordinator.releaseGeneration()).isEqualTo(1L);
        assertThat(signals).hasValue(1);
    }

    @Test
    void unlimitedGateReleaseDoesNotAdvanceGeneration() {
        TaskAdmissionGate gate = gate(-1, true);
        AtomicInteger signals = new AtomicInteger();
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null, () -> List.of(signals::incrementAndGet));

        coordinator.release();

        assertThat(coordinator.releaseGeneration()).isZero();
        assertThat(signals).hasValue(0);
    }

    @Test
    void responseScopeDoesNotAcquireWhenSyncMode() {
        TaskAdmissionGate gate = gate(1, true);
        AdmissionReleaseCoordinator coordinator = new AdmissionReleaseCoordinator(gate, mock(MainEventBus.class), null,
                properties("sync"), null);

        assertThat(coordinator.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE)).isEmpty();
        verify(gate, never()).tryAcquire();
    }
}
