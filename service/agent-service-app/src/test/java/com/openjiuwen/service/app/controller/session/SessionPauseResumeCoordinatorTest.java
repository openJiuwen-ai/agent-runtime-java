/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Tests for the pause/resume orchestration state machine (issue #117):
 * debounce, admission-gate rejection, asynchronous acceptance, and the
 * admission slot release on failed continuation.
 *
 * @since 0.1.5
 */
class SessionPauseResumeCoordinatorTest {
    private static final long TEST_TIMEOUT_SECONDS = 5L;

    private DirectExecutor directExecutor;
    private ActiveStreamInterruptor interruptor;
    private ObjectProvider<ServeOrchestrator> orchestratorProvider;
    private ObjectProvider<TaskAdmissionGate> gateProvider;
    private ServeOrchestrator orchestrator;
    private TaskAdmissionGate gate;
    private AtomicInteger interruptCount;

    @BeforeEach
    void setUp() {
        directExecutor = new DirectExecutor();
        interruptCount = new AtomicInteger();
        orchestrator = Mockito.mock(ServeOrchestrator.class);
        // Default stub: the orchestrator reports session-operations support, so
        // pause/resume pass the capability gate. Individual tests override this
        // to exercise the unsupported rejection path.
        when(orchestrator.supportsSessionOperations()).thenReturn(true);
        orchestratorProvider = providerOf(orchestrator);
        interruptor = new ActiveStreamInterruptor(orchestratorProvider,
                List.of((conversationId, reason) -> interruptCount.incrementAndGet()));
        gate = Mockito.mock(TaskAdmissionGate.class);
        gateProvider = providerOf(gate);
    }

    @AfterEach
    void tearDown() {
        Mockito.reset(orchestrator, gate);
    }

    @Test
    @Tag("smoke")
    void pauseAcceptsAsynchronouslyAndInterruptsOnce() throws InterruptedException {
        SessionPauseResumeCoordinator coordinator = newCoordinator();
        CountDownLatch interrupted = new CountDownLatch(1);
        interruptor = new ActiveStreamInterruptor(providerOf(null),
                List.of((conversationId, reason) -> {
                    interruptCount.incrementAndGet();
                    interrupted.countDown();
                }));
        SessionPauseResumeCoordinator asyncCoordinator = newCoordinator();

        SessionOperationResult result = asyncCoordinator.pause("session-1", "op-1", "quota");

        assertThat(result.isAccepted()).isTrue();
        assertThat(result.state()).isEqualTo(SessionState.PAUSED);
        assertThat(result.isAlreadyInState()).isFalse();
        assertThat(interrupted.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)).isTrue();
        assertThat(interruptCount.get()).isEqualTo(1);
    }

    @Test
    void pauseWithinDebounceWindowMergesRequests() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult first = coordinator.pause("session-2", "op-1", "quota");
        SessionOperationResult second = coordinator.pause("session-2", "op-2", "quota");

        assertThat(first.isAccepted()).isTrue();
        assertThat(second.isAccepted()).isTrue();
        assertThat(second.isAlreadyInState()).isTrue();
        assertThat(interruptCount.get()).isEqualTo(1);
    }

    @Test
    void pauseBlankSessionIdRejected() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.pause(" ", "op-1", null);

        assertThat(result.isAccepted()).isFalse();
        assertThat(interruptCount.get()).isZero();
    }

    @Test
    @Tag("smoke")
    void resumeAcquiresAdmissionAndContinues() {
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-3", "op-1");

        assertThat(result.isAccepted()).isTrue();
        assertThat(result.state()).isEqualTo(SessionState.RUNNING);
        Mockito.verify(gate).tryAcquire();
        Mockito.verify(orchestrator).resumeSession("session-3");
    }

    @Test
    void resumeWithFullGateKeepsSessionPaused() {
        when(gate.tryAcquire()).thenReturn(false);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-4", "op-1");

        assertThat(result.isAccepted()).isFalse();
        assertThat(result.state()).isEqualTo(SessionState.PAUSED);
        Mockito.verify(orchestrator, Mockito.never()).resumeSession(Mockito.anyString());
    }

    @Test
    void resumeWithoutGateStillContinues() {
        gateProvider = providerOf(null);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-5", "op-1");

        assertThat(result.isAccepted()).isTrue();
        Mockito.verify(orchestrator).resumeSession("session-5");
    }

    @Test
    void resumeContinuationFailureReleasesAdmissionSlot() {
        when(gate.tryAcquire()).thenReturn(true);
        Mockito.doThrow(new IllegalStateException("continuation failed"))
                .when(orchestrator).resumeSession(Mockito.anyString());
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-6", "op-1");

        assertThat(result.isAccepted()).isTrue();
        Mockito.verify(gate).release();
    }

    @Test
    void resumeContinuationSuccessAlsoReleasesAdmissionSlot() {
        // The continuation runs through the internal execution chain the gate
        // does not track; holding the slot beyond the resume work would leak
        // quota one resume at a time.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-gate-ok", "op-1");

        assertThat(result.isAccepted()).isTrue();
        Mockito.verify(orchestrator).resumeSession("session-gate-ok");
        Mockito.verify(gate).release();
    }

    @Test
    void terminateInterruptsThroughSharedChain() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.terminate("session-7", "op-1");

        assertThat(result.isAccepted()).isTrue();
        assertThat(result.state()).isEqualTo(SessionState.TERMINATED);
        assertThat(interruptCount.get()).isEqualTo(1);
    }

    @Test
    void pausePublishesIntentThroughOrchestratorBeforeInterrupt() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.pause("session-pause-intent", "op-9", "quota");

        assertThat(result.isAccepted()).isTrue();
        org.mockito.ArgumentCaptor<Map<String, Object>> infoCaptor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        Mockito.verify(orchestrator).requestPause(
                org.mockito.ArgumentMatchers.eq("session-pause-intent"), infoCaptor.capture());
        assertThat(infoCaptor.getValue())
                .containsEntry("operator", "op-9")
                .containsEntry("reason", "quota");
        assertThat(infoCaptor.getValue()).containsKey("requestedAt");
        // The shared cancel chain still runs with the user-request reason.
        Mockito.verify(orchestrator).cancelActive("session-pause-intent");
        assertThat(interruptCount.get()).isEqualTo(1);
    }

    @Test
    void pauseIntentPublishFailureAbortsPauseAndRollsBackState() {
        // Interrupting without a published intent would end the stream with no
        // persisted PAUSED cursor: the pause must abort instead, keeping the
        // session running and dropping the recorded paused state.
        Mockito.doThrow(new IllegalStateException("publish failed"))
                .when(orchestrator).requestPause(Mockito.anyString(), Mockito.anyMap());
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.pause("session-pause-fail", "op-10", "quota");

        assertThat(result.isAccepted()).isTrue();
        Mockito.verify(orchestrator, Mockito.never()).cancelActive("session-pause-fail");
        assertThat(interruptCount.get()).isZero();
        assertThat(coordinator.managedState("session-pause-fail")).isNull();
    }

    @Test
    void pauseWithoutOrchestratorRejectedSynchronously() {
        orchestratorProvider = providerOf(null);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.pause("session-pause-no-orch", "op-14", "quota");

        assertThat(result.isAccepted()).isFalse();
        assertThat(interruptCount.get()).isZero();
        assertThat(coordinator.managedState("session-pause-no-orch")).isNull();
    }

    @Test
    void pauseWithUnsupportedOrchestratorRejectedSynchronously() {
        when(orchestrator.supportsSessionOperations()).thenReturn(false);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.pause("session-pause-unsupported", "op-19", "quota");

        assertThat(result.isAccepted()).isFalse();
        Mockito.verify(orchestrator, Mockito.never()).requestPause(Mockito.anyString(), Mockito.anyMap());
        assertThat(interruptCount.get()).isZero();
        assertThat(coordinator.managedState("session-pause-unsupported")).isNull();
    }

    @Test
    void resumeWithUnsupportedOrchestratorRejectedSynchronously() {
        when(orchestrator.supportsSessionOperations()).thenReturn(false);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-resume-unsupported", "op-20");

        assertThat(result.isAccepted()).isFalse();
        Mockito.verify(orchestrator, Mockito.never()).resumeSession(Mockito.anyString());
        Mockito.verify(gate, Mockito.never()).tryAcquire();
    }

    @Test
    void pauseCarriesCallerTenantInsideIntentMetadata() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        coordinator.pause("session-pause-tenant", "op-15", "tenant-a", "quota");

        org.mockito.ArgumentCaptor<Map<String, Object>> infoCaptor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        Mockito.verify(orchestrator).requestPause(
                org.mockito.ArgumentMatchers.eq("session-pause-tenant"), infoCaptor.capture());
        assertThat(infoCaptor.getValue())
                .containsEntry(SessionPauseResumeCoordinator.TENANT_ID_KEY, "tenant-a");
    }

    @Test
    void pauseWithoutTenantOmitsTenantKeyFromIntentMetadata() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        coordinator.pause("session-pause-no-tenant", "op-16", null, "quota");

        org.mockito.ArgumentCaptor<Map<String, Object>> infoCaptor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        Mockito.verify(orchestrator).requestPause(
                org.mockito.ArgumentMatchers.eq("session-pause-no-tenant"), infoCaptor.capture());
        assertThat(infoCaptor.getValue()).doesNotContainKey(SessionPauseResumeCoordinator.TENANT_ID_KEY);
    }

    @Test
    void terminateDoesNotPublishPauseIntent() {
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        coordinator.terminate("session-terminate-only", "op-11");

        Mockito.verify(orchestrator, Mockito.never())
                .requestPause(Mockito.anyString(), Mockito.anyMap());
    }

    @Test
    void failedResumeOfNeverPausedSessionDoesNotMarkItPaused() {
        // A session the coordinator never recorded as paused (e.g. admitted
        // through the resume path while idle) must not be flipped into the
        // PAUSED registry state by a failed continuation.
        when(gate.tryAcquire()).thenReturn(true);
        Mockito.doThrow(new IllegalStateException("no paused cursor"))
                .when(orchestrator).resumeSession(Mockito.anyString());
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult result = coordinator.resume("session-idle-resume", "op-17");

        assertThat(result.isAccepted()).isTrue();
        assertThat(coordinator.managedState("session-idle-resume")).isNull();
    }

    @Test
    void failedResumeOfPausedSessionRestoresPausedState() {
        when(gate.tryAcquire()).thenReturn(true);
        Mockito.doThrow(new IllegalStateException("no paused cursor"))
                .when(orchestrator).resumeSession(Mockito.anyString());
        SessionPauseResumeCoordinator coordinator = newCoordinator();
        coordinator.pause("session-failed-resume", "op-18", "quota");

        coordinator.resume("session-failed-resume", "op-18");

        assertThat(coordinator.managedState("session-failed-resume")).isEqualTo(SessionState.PAUSED);
    }

    @Test
    void compactSessionDelegatesSynchronouslyToOrchestrator() {
        Map<String, Object> compactResult = Map.of("session_id", "session-compact", "result", "compressed");
        when(orchestrator.compactSession(Mockito.eq("session-compact"), Mockito.any()))
                .thenReturn(compactResult);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        Map<String, Object> result = coordinator.compactSession("session-compact", "op-12", null);

        assertThat(result).containsEntry("result", "compressed");
        Mockito.verify(orchestrator).compactSession(Mockito.eq("session-compact"), Mockito.any());
    }

    @Test
    void compactSessionWithoutOrchestratorFails() {
        orchestratorProvider = providerOf(null);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> coordinator.compactSession("session-compact-none", "op-13", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No ServeOrchestrator available");
    }

    @Test
    void concurrentResumeOnlyOneContinuationWins() throws Exception {
        // Two resumes racing on one paused session must yield
        // exactly one accepted continuation; the loser is rejected against
        // the live single-flight claim instead of starting a second
        // continuation from the same paused boundary.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        ExecutorService raceExecutor = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<Future<SessionOperationResult>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(raceExecutor.submit(() -> {
                    barrier.await(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    return coordinator.resume("session-race", "op-" + Thread.currentThread().getName());
                }));
            }
            SessionOperationResult first = results.get(0).get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            SessionOperationResult second = results.get(1).get(TEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            long acceptedCount = Stream.of(first, second).filter(SessionOperationResult::isAccepted).count();
            long rejectedCount = Stream.of(first, second).filter(result -> !result.isAccepted()).count();
            assertThat(acceptedCount).isEqualTo(1);
            assertThat(rejectedCount).isEqualTo(1);
            Mockito.verify(orchestrator, Mockito.times(1)).resumeSession("session-race");
            Mockito.verify(gate, Mockito.times(1)).release();
        } finally {
            raceExecutor.shutdownNow();
        }
    }

    @Test
    void sequentialSecondResumeIsRejectedAfterClaimOutlivesContinuation() {
        // The single-flight claim outlives a successful continuation on
        // purpose: the continuation's RUNNING registration is invisible to
        // this coordinator, so a third resume arriving before the session is
        // observable as RUNNING must still be rejected.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult first = coordinator.resume("session-claim", "op-1");
        SessionOperationResult second = coordinator.resume("session-claim", "op-2");

        assertThat(first.isAccepted()).isTrue();
        assertThat(second.isAccepted()).isFalse();
        assertThat(second.state()).isEqualTo(SessionState.RUNNING);
        assertThat(second.detail()).contains("already in flight");
        Mockito.verify(orchestrator, Mockito.times(1)).resumeSession("session-claim");
    }

    @Test
    void failedResumeReleasesClaimForRetry() {
        // A failed continuation releases the claim: retrying the resume must
        // start a fresh continuation from the still-persisted paused boundary.
        when(gate.tryAcquire()).thenReturn(true);
        Mockito.doThrow(new IllegalStateException("continuation failed"))
                .when(orchestrator).resumeSession("session-retry");
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult failed = coordinator.resume("session-retry", "op-1");
        Mockito.doNothing().when(orchestrator).resumeSession(Mockito.anyString());
        SessionOperationResult retried = coordinator.resume("session-retry", "op-2");

        assertThat(failed.isAccepted()).isTrue();
        assertThat(retried.isAccepted()).isTrue();
        Mockito.verify(orchestrator, Mockito.times(2)).resumeSession("session-retry");
    }

    @Test
    void admissionRejectionReleasesClaimForRetry() {
        // A full admission gate rejects before the claim is held, so the
        // session stays resumable once capacity frees up.
        when(gate.tryAcquire()).thenReturn(false);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult rejected = coordinator.resume("session-gate-retry", "op-1");

        assertThat(rejected.isAccepted()).isFalse();
        assertThat(rejected.detail()).contains("gate is full");
        Mockito.verify(orchestrator, Mockito.never()).resumeSession(Mockito.anyString());

        when(gate.tryAcquire()).thenReturn(true);
        SessionOperationResult retried = coordinator.resume("session-gate-retry", "op-2");

        assertThat(retried.isAccepted()).isTrue();
        Mockito.verify(orchestrator, Mockito.times(1)).resumeSession("session-gate-retry");
    }

    @Test
    void pauseAfterResumeSupersedesClaimAndAllowsNextResume() {
        // A pause supersedes a live resume claim: the next resume continues
        // from the new paused boundary and must not be rejected against the
        // stale claim of the superseded continuation.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult resumed = coordinator.resume("session-cycle", "op-1");
        SessionOperationResult paused = coordinator.pause("session-cycle", "op-2", null);
        SessionOperationResult resumedAgain = coordinator.resume("session-cycle", "op-3");

        assertThat(resumed.isAccepted()).isTrue();
        assertThat(paused.isAccepted()).isTrue();
        assertThat(resumedAgain.isAccepted()).isTrue();
        Mockito.verify(orchestrator, Mockito.times(2)).resumeSession("session-cycle");
    }

    @Test
    void terminateAfterResumeSupersedesClaim() {
        // A terminate supersedes a live resume claim: the session is final,
        // the stale claim must not reject anything anymore, and the managed
        // state reports TERMINATED rather than the pre-resume record.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        SessionOperationResult resumed = coordinator.resume("session-final", "op-1");
        SessionOperationResult terminated = coordinator.terminate("session-final", "op-2");
        SessionState state = coordinator.managedState("session-final");

        assertThat(resumed.isAccepted()).isTrue();
        assertThat(terminated.isAccepted()).isTrue();
        assertThat(state).isEqualTo(SessionState.TERMINATED);
    }

    @Test
    void managedStateReportsRunningForLiveResumeClaim() {
        // A live resume claim reads as RUNNING: state queries must not report
        // the pre-resume PAUSED record once the continuation is claimed.
        when(gate.tryAcquire()).thenReturn(true);
        SessionPauseResumeCoordinator coordinator = newCoordinator();

        coordinator.resume("session-state", "op-1");

        assertThat(coordinator.managedState("session-state")).isEqualTo(SessionState.RUNNING);
    }

    private SessionPauseResumeCoordinator newCoordinator() {
        return new SessionPauseResumeCoordinator(orchestratorProvider, interruptor, gateProvider, directExecutor);
    }

    private static <T> ObjectProvider<T> providerOf(T value) {
        @SuppressWarnings("unchecked")
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    /** Executor running work inline so asynchronous paths become deterministic. */
    private static final class DirectExecutor implements Executor {
        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }
}
