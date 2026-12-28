/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.concurrency;

import java.util.Optional;

/**
 * Package-internal underlying admission ticket contract backing the ownership handles.
 *
 * <p>State transitions are guarded by the concrete ticket implementation; callers must use
 * the ownership handles instead of splitting check-and-release into separate operations.</p>
 */
interface AdmissionTicket {
    /**
     * Transfers ownership from the current poll handle to a new execution handle.
     *
     * @return execution ticket handle, or empty when the ticket is not pre-acquired
     */
    Optional<ExecutionTicket> bindToExecution();

    /**
     * Closes the ticket when the supplied poll handle is the current owner.
     *
     * @param handle poll handle to close
     * @return {@code true} when the ticket was closed by this call
     */
    boolean closeIfCurrent(PollTicket handle);

    /**
     * Abandons the ticket when the supplied execution handle is the current owner and the
     * ticket has not been adopted.
     *
     * @param handle execution handle to abandon
     * @return {@code true} when the ticket was abandoned by this call
     */
    boolean abandonIfCurrent(ExecutionTicket handle);

    /**
     * Returns whether the supplied execution handle is the current execution owner.
     *
     * @param handle execution handle to check
     * @return {@code true} when the handle owns the current execution state
     */
    boolean isCurrentExecution(ExecutionTicket handle);

    /**
     * Marks the ticket adopted when the supplied execution handle is still current.
     *
     * @param handle execution handle to adopt
     * @return {@code true} when the ticket was marked adopted
     */
    boolean markAdopted(ExecutionTicket handle);
}
