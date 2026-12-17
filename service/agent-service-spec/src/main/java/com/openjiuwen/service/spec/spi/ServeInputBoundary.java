/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.spi;

/**
 * Lifecycle of one admitted input, owned by an in-process extension.
 *
 * @since 0.1.5
 */
public interface ServeInputBoundary {
    /**
     * Returns the extension-owned identity for this input.
     *
     * @return request-local context
     */
    Object context();

    /**
     * Receives the runtime's accepted result for this input.
     *
     * @param state the accepted result
     */
    void finish(ServeRootState state);
}
