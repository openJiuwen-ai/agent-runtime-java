/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import com.openjiuwen.service.spec.output.OutputPublisher;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Optional;

/**
 * What the runtime engine gives an agent to report on a run, with the requests the agent may
 * hand to the engine.
 *
 * <p>It is a {@link QueryStreamObserver}: chunks sent to it become the output of the run. The
 * other methods are the typed requests an agent may make while it runs.
 *
 * @since 0.1.6
 */
public interface GoalRunObserver extends QueryStreamObserver {
    /**
     * Asks the runtime engine to call a remote capability. The run ends with the request; the
     * engine continues the goal when the result arrives.
     *
     * @param request the call to make
     */
    void remoteCall(RemoteCallRequest request);

    /**
     * Returns what the run is about: its goal, why it started and what a control asks for.
     *
     * @return the context of the run
     */
    RunContext context();

    /**
     * Returns the publisher bound to this call, when supported by the host.
     *
     * @return publisher for this run, if available
     */
    default Optional<OutputPublisher> outputPublisher() {
        return Optional.empty();
    }
}
