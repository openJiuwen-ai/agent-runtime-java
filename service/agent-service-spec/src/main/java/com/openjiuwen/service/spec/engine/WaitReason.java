/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Why a task is waiting.
 *
 * @since 0.1.6
 */
public enum WaitReason {
    /** The agent needs the user to answer. */
    USER_INPUT,
    /** A remote operation has not delivered its result yet. */
    EXTERNAL_RESULT
}
