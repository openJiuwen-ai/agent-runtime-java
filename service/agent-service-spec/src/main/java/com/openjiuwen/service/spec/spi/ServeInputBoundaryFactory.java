/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.spi;

import com.openjiuwen.service.spec.dto.ServeRequest;

/**
 * Optional host extension for observing admitted user inputs.
 *
 * @since 0.1.5
 */
@FunctionalInterface
public interface ServeInputBoundaryFactory {
    /**
     * Creates a boundary after the runtime prepares the request for execution.
     *
     * @param request admitted request
     * @return the new boundary, or null when the host has no active listener
     */
    ServeInputBoundary open(ServeRequest request);
}
