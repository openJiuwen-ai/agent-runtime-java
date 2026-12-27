/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Unit tests for the dual-handle admission ticket state machine.
 */
class DefaultAdmissionTicketTest {
    @Test
    void pollTicketClosesOnceAndStaleHandleCannotCloseAgain() {
        AtomicInteger releases = new AtomicInteger();
        DefaultAdmissionTicket ticket = new DefaultAdmissionTicket(releases::incrementAndGet);
        PollTicket poll = ticket.pollTicket();

        assertThat(poll.closeIfCurrent()).isTrue();
        assertThat(releases).hasValue(1);
        assertThat(poll.closeIfCurrent()).isFalse();
        assertThat(releases).hasValue(1);
    }

    @Test
    void bindingInvalidatesPollHandleAndAbandonReleasesOnce() {
        AtomicInteger releases = new AtomicInteger();
        DefaultAdmissionTicket ticket = new DefaultAdmissionTicket(releases::incrementAndGet);
        PollTicket poll = ticket.pollTicket();

        Optional<ExecutionTicket> execution = ticket.bindToExecution();
        assertThat(execution).isPresent();
        assertThat(poll.closeIfCurrent()).isFalse();
        assertThat(releases).hasValue(0);

        assertThat(execution.orElseThrow().abandonBeforeStart()).isTrue();
        assertThat(releases).hasValue(1);
        assertThat(execution.orElseThrow().abandonBeforeStart()).isFalse();
        assertThat(poll.closeIfCurrent()).isFalse();
        assertThat(releases).hasValue(1);
    }

    @Test
    void adoptedTicketCannotBeAbandonedOrClosedByOldHandles() {
        AtomicInteger releases = new AtomicInteger();
        DefaultAdmissionTicket ticket = new DefaultAdmissionTicket(releases::incrementAndGet);
        PollTicket poll = ticket.pollTicket();
        ExecutionTicket execution = ticket.bindToExecution().orElseThrow();

        assertThat(ticket.markAdopted(execution)).isTrue();
        assertThat(execution.abandonBeforeStart()).isFalse();
        assertThat(poll.closeIfCurrent()).isFalse();
        assertThat(ticket.markAdopted(execution)).isFalse();
        assertThat(releases).hasValue(0);
    }

    @Test
    void nonCurrentHandlesCannotCloseOrAbandonAnotherTicket() {
        AtomicInteger releases = new AtomicInteger();
        DefaultAdmissionTicket first = new DefaultAdmissionTicket(releases::incrementAndGet);
        DefaultAdmissionTicket second = new DefaultAdmissionTicket(releases::incrementAndGet);
        PollTicket firstPoll = first.pollTicket();
        PollTicket secondPoll = second.pollTicket();
        ExecutionTicket firstExecution = first.bindToExecution().orElseThrow();

        assertThat(second.closeIfCurrent(firstPoll)).isFalse();
        assertThat(second.abandonIfCurrent(firstExecution)).isFalse();
        assertThat(releases).hasValue(0);

        assertThat(firstExecution.abandonBeforeStart()).isTrue();
        assertThat(releases).hasValue(1);
        assertThat(secondPoll.closeIfCurrent()).isTrue();
        assertThat(releases).hasValue(2);
    }

    @Test
    void bindingTwiceIsRejected() {
        DefaultAdmissionTicket ticket = new DefaultAdmissionTicket(() -> {
        });
        assertThat(ticket.bindToExecution()).isPresent();
        assertThat(ticket.bindToExecution()).isEmpty();
    }
}
