/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.ExecutionTicket;

/**
 * App-internal callback used by async continuation attempts that were dispatched but not
 * adopted by the executor. Created by the orchestrator and wired into the continuation; never
 * registered as a Spring bean.
 *
 * @since 0.1.6
 */
public interface RecoveryDeferredCallback {
    /**
     * Deferred recovery attempt facts.
     */
    record RecoveryDeferred(String parentTaskId, String batchId, String roundToken, String recoveryClaimId,
            String reason, ExecutionTicket executionTicketOrNull) {
    }

    /**
     * Releases the resume claim, returns RESUMING to READY_TO_RESUME, and abandons any
     * still-current pre-start execution ticket.
     *
     * @param deferred deferred attempt facts
     */
    void onDeferred(RecoveryDeferred deferred);
}
