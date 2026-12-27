/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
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

    private final boolean isSuccessful;
    private final Map<String, Object> result;
    private final String code;
    private final String message;
    private final Map<String, Object> details;

    private HandlerResult(boolean isSuccessful, Map<String, Object> result, String code, String message,
            Map<String, Object> details) {
        this.isSuccessful = isSuccessful;
        this.result = result;
        this.code = code;
        this.message = message;
        this.details = details;
    }

    /**
     * A successful outcome.
     *
     * @param result business result placed at body.result
     * @return the outcome
     */
    public static HandlerResult ok(Map<String, Object> result) {
        return new HandlerResult(true, result == null ? new LinkedHashMap<>() : result, null, null, Map.of());
    }

    /**
     * A failed outcome with a business code.
     *
     * @param code business code, one of the codes in E2AConstants
     * @param message human readable text
     * @return the outcome
     */
    public static HandlerResult fail(String code, String message) {
        return fail(code, message, Map.of());
    }

    /**
     * A failed outcome with a business code and further fields for the caller.
     *
     * @param code business code, one of the codes in E2AConstants
     * @param message human readable text
     * @param details further fields placed next to the code in {@code body.details}, which the gateway hands to the
     *                WebUI; {@code code} and {@code error} cannot be overridden
     * @return the outcome
     */
    public static HandlerResult fail(String code, String message, Map<String, Object> details) {
        return new HandlerResult(false, null, code, message, details == null ? Map.of() : details);
    }

    /**
     * Returns whether the handler succeeded.
     *
     * @return whether the handler succeeded
     */
    public boolean isSuccess() {
        return isSuccessful;
    }

    /**
     * Returns the business result, never {@code null} on success.
     *
     * @return the business result, never {@code null} on success
     */
    public Map<String, Object> getResult() {
        return result;
    }

    /**
     * Returns the business code, {@code null} on success.
     *
     * @return the business code, {@code null} on success
     */
    public String getCode() {
        return code;
    }

    /**
     * Returns the human readable text, {@code null} on success.
     *
     * @return the human readable text, {@code null} on success
     */
    public String getMessage() {
        return message;
    }

    /**
     * Returns the further fields of a failure, never {@code null}.
     *
     * @return the further fields of a failure, never {@code null}
     */
    public Map<String, Object> getDetails() {
        return details;
    }
}
