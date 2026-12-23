/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import reactor.core.publisher.Mono;

/**
 * Calls remote capabilities on behalf of tasks.
 *
 * <p>The runtime engine calls remote capabilities only through this interface, so the engine does
 * not depend on any remote protocol. The deployment supplies the implementation; it binds the
 * interface to a protocol such as A2A.
 *
 * @since 0.1.6
 */
public interface RemoteInvoker {

    /**
     * Calls a remote capability.
     *
     * <p>The returned publisher completes with the first outcome: a final result, an acceptance,
     * a question for the user, or a failure. When the outcome is an acceptance, the final result
     * arrives later through a callback and is handed to the
     * {@link RemoteResultSink} given to {@link #bind(RemoteResultSink)}.
     *
     * <p>The implementation must not block the subscribing thread while it waits.
     *
     * @param call the call to make
     * @return the first outcome of the operation
     */
    Mono<RemoteResult> invoke(RemoteCall call);

    /**
     * Forwards the user's answer to a question a remote capability asked.
     *
     * @param operationId identifier of the operation that asked
     * @param answer the user's answer
     * @return the next outcome of the operation
     */
    Mono<RemoteResult> reply(String operationId, Object answer);

    /**
     * Asks the remote capability to stop an operation. Work already done is not undone.
     *
     * @param operationId identifier of the operation
     * @return a publisher that completes when the request was sent
     */
    Mono<Void> cancel(String operationId);

    /**
     * Gives the invoker the place to hand in results that arrive after a call returned.
     *
     * <p>The runtime engine calls it once, before the first call.
     *
     * @param sink where to hand in late results
     */
    default void bind(RemoteResultSink sink) {
    }
}
