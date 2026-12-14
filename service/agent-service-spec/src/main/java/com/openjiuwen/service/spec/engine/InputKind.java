/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

/**
 * Why a run of an agent started.
 *
 * @since 0.1.6
 */
public enum InputKind {
    /** The user said something that belongs to the goal. */
    INPUT,
    /** The user changed what the goal is about, for example by cancelling or pausing it. */
    MODIFICATION,
    /** A remote capability delivered the result of a call. */
    REMOTE_RESULT,
    /** A program controls the goal. */
    CONTROL
}
