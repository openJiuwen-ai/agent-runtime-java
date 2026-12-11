/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.spi;

/**
 * Accepted result of a single input execution. This is an in-process contract.
 *
 * @since 0.1.5
 */
public enum ServeRootState {
    COMPLETED,
    WAITING_INPUT,
    FAILED,
    CANCELLED
}
