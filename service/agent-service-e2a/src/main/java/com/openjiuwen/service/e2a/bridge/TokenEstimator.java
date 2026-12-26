/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import com.openjiuwen.service.spec.dto.ServeRequest;

/**
 * Estimates the token count of a request.
 *
 * <p>The protocol layer needs the estimate to track context usage but must not depend on agent-core, whose
 * {@code ContextUtils.estimateTokens} is the reference implementation. The agent adapter provides that
 * implementation; the server module injects it at startup.
 *
 * @since 2026-12-18
 */
@FunctionalInterface
public interface TokenEstimator {

    /**
     * Estimate the tokens of a request.
     *
     * @param request the request about to be executed
     * @return estimated token count, never negative
     */
    int estimate(ServeRequest request);
}
