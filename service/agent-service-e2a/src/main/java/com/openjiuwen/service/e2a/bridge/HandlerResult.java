/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.e2a.bridge;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Outcome of one RPC as reported by a handler.
 *
 * <p>A handler either succeeds and returns a business result, or fails with a business code and a message.
 * The dispatcher turns the outcome into a terminal frame: a success into {@code e2a.complete}, a failure into
 * an error frame whose business code sits at {@code body.details.code}, where the gateway reads it.
 *
 * @since 2026-12-18
 */
public final class HandlerResult {

    private final boolean success;
    private final Map<String, Object> result;
    private final String code;
    private final String message;

    private HandlerResult(boolean success, Map<String, Object> result, String code, String message) {
        this.success = success;
        this.result = result;
        this.code = code;
        this.message = message;
    }

    /**
     * A successful outcome.
     *
     * @param result business result placed at body.result
     * @return the outcome
     */
    public static HandlerResult ok(Map<String, Object> result) {
        return new HandlerResult(true, result == null ? new LinkedHashMap<>() : result, null, null);
    }

    /**
     * A failed outcome with a business code.
     *
     * @param code business code, one of the codes in E2AConstants
     * @param message human readable text
     * @return the outcome
     */
    public static HandlerResult fail(String code, String message) {
        return new HandlerResult(false, null, code, message);
    }

    /** True when the handler succeeded. */
    public boolean isSuccess() {
        return success;
    }

    /** The business result, never null on success. */
    public Map<String, Object> getResult() {
        return result;
    }

    /** The business code, null on success. */
    public String getCode() {
        return code;
    }

    /** The human readable text, null on success. */
    public String getMessage() {
        return message;
    }
}
