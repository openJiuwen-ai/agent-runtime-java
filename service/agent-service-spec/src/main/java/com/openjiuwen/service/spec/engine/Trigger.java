/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * What caused an input to reach a task.
 *
 * @since 0.1.6
 */
public enum Trigger {
    /** The user sent a message. */
    USER_INPUT,
    /** A remote operation delivered its result. */
    EXTERNAL_RESULT,
    /** A control command was issued. */
    CONTROL
}
