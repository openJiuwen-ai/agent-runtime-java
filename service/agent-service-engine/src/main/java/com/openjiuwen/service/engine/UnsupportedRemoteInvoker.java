/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.RemoteCall;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.RemoteResult;

import reactor.core.publisher.Mono;

/**
 * The remote invoker of an engine that was created without one.
 *
 * <p>Every call fails at once, which makes the task that asked for it fail with a clear reason
 * instead of waiting forever.
 *
 * @since 0.1.6
 */
final class UnsupportedRemoteInvoker implements RemoteInvoker {

    private static final String REASON = "remote calls are not supported by this runtime";

    @Override
    public Mono<RemoteResult> invoke(RemoteCall call) {
        return Mono.just(new RemoteResult(call.operationId(), RemoteOutcome.FAILED, REASON, null));
    }

    @Override
    public Mono<RemoteResult> reply(String operationId, Object answer) {
        return Mono.just(new RemoteResult(operationId, RemoteOutcome.FAILED, REASON, null));
    }

    @Override
    public Mono<Void> cancel(String operationId) {
        return Mono.empty();
    }
}
