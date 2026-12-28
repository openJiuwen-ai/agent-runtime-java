/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.Optional;

/**
 * Default atomic admission ticket implementation with dual ownership handles.
 *
 * <p>State machine: {@code PRE_ACQUIRED -> EXECUTION_BOUND -> ADOPTED}, with
 * {@code PRE_ACQUIRED -> CLOSED} and {@code EXECUTION_BOUND -> CLOSED} for unused permits.
 * Closing or abandoning returns the slot count through the supplied release callback, while
 * adoption transfers release ownership to the round lease.</p>
 */
final class DefaultAdmissionTicket implements AdmissionTicket {
    private static final Logger log = LoggerFactory.getLogger(DefaultAdmissionTicket.class);

    private final Runnable releaseCount;
    private final PollHandle pollHandle;
    private State state = State.PRE_ACQUIRED;
    private ExecutionHandle executionHandle;
    private boolean isReleased;
    private boolean isClosedByPollHandle;

    DefaultAdmissionTicket(Runnable releaseCount) {
        this.releaseCount = Objects.requireNonNull(releaseCount, "releaseCount is required");
        this.pollHandle = new PollHandle(this);
    }

    PollTicket pollTicket() {
        return pollHandle;
    }

    @Override
    public synchronized Optional<ExecutionTicket> bindToExecution() {
        if (state != State.PRE_ACQUIRED) {
            log.warn("[CONCURRENCY] admission_bind_rejected state={} reason=\"ticket is not pre-acquired\"", state);
            return Optional.empty();
        }
        state = State.EXECUTION_BOUND;
        executionHandle = new ExecutionHandle(this);
        return Optional.of(executionHandle);
    }

    @Override
    public synchronized boolean closeIfCurrent(PollTicket handle) {
        if (state == State.CLOSED && handle == pollHandle && isClosedByPollHandle) {
            return false;
        }
        if (state != State.PRE_ACQUIRED || handle != pollHandle) {
            log.warn("[CONCURRENCY] admission_close_rejected state={} reason=\"handle is not current poll owner\"",
                    state);
            return false;
        }
        state = State.CLOSED;
        isClosedByPollHandle = true;
        releaseOnce();
        return true;
    }

    @Override
    public synchronized boolean abandonIfCurrent(ExecutionTicket handle) {
        if (state == State.CLOSED && handle != null && handle == executionHandle) {
            return false;
        }
        if (state != State.EXECUTION_BOUND || handle == null || handle != executionHandle) {
            log.warn("[CONCURRENCY] admission_abandon_rejected state={} "
                    + "reason=\"handle is not current execution owner\"", state);
            return false;
        }
        state = State.CLOSED;
        isClosedByPollHandle = false;
        releaseOnce();
        return true;
    }

    @Override
    public synchronized boolean isCurrentExecution(ExecutionTicket handle) {
        return state == State.EXECUTION_BOUND && handle != null && handle == executionHandle;
    }

    @Override
    public synchronized boolean markAdopted(ExecutionTicket handle) {
        if (state != State.EXECUTION_BOUND || handle == null || handle != executionHandle) {
            log.warn("[CONCURRENCY] admission_adopt_rejected state={} reason=\"handle is not current execution owner\"",
                    state);
            return false;
        }
        state = State.ADOPTED;
        return true;
    }

    private void releaseOnce() {
        if (isReleased) {
            return;
        }
        isReleased = true;
        releaseCount.run();
    }

    static final class PollHandle implements PollTicket {
        private final DefaultAdmissionTicket ticket;

        private PollHandle(DefaultAdmissionTicket ticket) {
            this.ticket = ticket;
        }

        DefaultAdmissionTicket owner() {
            return ticket;
        }

        @Override
        public boolean closeIfCurrent() {
            return ticket.closeIfCurrent(this);
        }
    }

    static final class ExecutionHandle implements ExecutionTicket {
        private final DefaultAdmissionTicket ticket;

        private ExecutionHandle(DefaultAdmissionTicket ticket) {
            this.ticket = ticket;
        }

        DefaultAdmissionTicket owner() {
            return ticket;
        }

        @Override
        public boolean abandonBeforeStart() {
            return ticket.abandonIfCurrent(this);
        }
    }

    private enum State {
        PRE_ACQUIRED,
        EXECUTION_BOUND,
        ADOPTED,
        CLOSED
    }
}
