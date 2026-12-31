/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Outcome of a call to a remote capability.
 *
 * @since 0.1.6
 */
public enum RemoteOutcome {
    /** The remote capability finished and returned its result. */
    COMPLETED,
    /** The remote capability accepted the work and delivers the result later. */
    ACCEPTED,
    /** The remote capability needs the user to answer a question before it can continue. */
    INPUT_REQUIRED,
    /** The remote capability failed. */
    FAILED
}
