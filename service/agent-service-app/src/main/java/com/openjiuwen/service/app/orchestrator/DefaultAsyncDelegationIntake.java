/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.PollTicket;

import java.util.Optional;

/**
 * Package-internal facade delegating {@link AsyncDelegationIntake} calls to the single
 * coordinator. Exposed as a bean through the orchestrator; the coordinator itself remains
 * package-private.
 */
final class DefaultAsyncDelegationIntake implements AsyncDelegationIntake {
    private final RemoteInvocationBatchCoordinator coordinator;

    DefaultAsyncDelegationIntake(RemoteInvocationBatchCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    @Override
    public PendingAdvanceResult tryAdvancePending() {
        return coordinator.tryAdvancePending() ? PendingAdvanceResult.ADVANCED : PendingAdvanceResult.NOT_ADVANCED;
    }

    @Override
    public RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptAccepted(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncAccepted fact) {
        return coordinator.acceptAccepted(pollTicketOrNull, fact);
    }

    @Override
    public RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptInputRequired(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncInputRequired fact) {
        return coordinator.acceptInputRequired(pollTicketOrNull, fact);
    }

    @Override
    public RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptTerminalTask(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncTerminalTask fact) {
        return coordinator.acceptTerminalTask(pollTicketOrNull, fact);
    }

    @Override
    public RemoteAsyncDelegationSink.AsyncDelegationReceipt acceptFailure(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncFailure fact) {
        return coordinator.acceptFailure(pollTicketOrNull, fact);
    }
}
