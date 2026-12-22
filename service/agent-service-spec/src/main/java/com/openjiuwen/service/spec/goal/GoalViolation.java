/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.goal;

/**
 * One reason why a context was rejected.
 *
 * @param field field the reason is about
 * @param code stable code of the reason
 * @param message explanation of the reason
 * @since 0.1.6
 */
public record GoalViolation(String field, String code, String message) {

    public static final String CODE_REQUIRED = "REQUIRED";
    public static final String CODE_INVALID = "INVALID";
    public static final String CODE_STALE = "STALE";
    public static final String CODE_STATE_CHANGE = "STATE_CHANGE";

    /** Creates a violation for a missing value. */
    public static GoalViolation required(String field, String message) {
        return new GoalViolation(field, CODE_REQUIRED, message);
    }

    /** Creates a violation for a value that is not allowed. */
    public static GoalViolation invalid(String field, String message) {
        return new GoalViolation(field, CODE_INVALID, message);
    }

    /** Creates a violation for a change of state that is not allowed. */
    public static GoalViolation stateChange(String message) {
        return new GoalViolation("status", CODE_STATE_CHANGE, message);
    }
}
