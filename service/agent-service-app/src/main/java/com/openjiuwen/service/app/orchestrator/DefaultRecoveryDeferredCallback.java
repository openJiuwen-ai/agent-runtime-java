/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.ExecutionTicket;

/**
 * Default non-bean {@link RecoveryDeferredCallback} backed by the single coordinator.
 */
final class DefaultRecoveryDeferredCallback implements RecoveryDeferredCallback {
    private final RemoteInvocationBatchCoordinator coordinator;

    DefaultRecoveryDeferredCallback(RemoteInvocationBatchCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    @Override
    public void onDeferred(RecoveryDeferred deferred) {
        if (deferred == null) {
            return;
        }
        ExecutionTicket ticket = deferred.executionTicketOrNull();
        if (ticket != null) {
            ticket.abandonBeforeStart();
        }
        coordinator.onRecoveryDeferred(deferred.parentTaskId(), deferred.batchId(), deferred.roundToken(),
                deferred.recoveryClaimId(), deferred.reason());
    }
}
