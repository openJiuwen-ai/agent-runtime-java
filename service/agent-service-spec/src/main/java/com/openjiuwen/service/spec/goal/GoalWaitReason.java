/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * Why a goal is waiting.
 *
 * @since 0.1.6
 */
public enum GoalWaitReason {
    /** The goal waits for the user to answer a confirmation, a clarification or a request. */
    USER_INPUT,
    /** The goal waits for a remote system to deliver a result. */
    EXTERNAL_RESULT
}
