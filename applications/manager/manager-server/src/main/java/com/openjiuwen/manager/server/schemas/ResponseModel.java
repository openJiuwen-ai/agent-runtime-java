/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schemas;

/**
 * Port of manager_server/schemas/common_schemas.py (ResponseModel).
 *
 * <p>Generic success envelope {@code {"code": 0, "message": "ok", "data": null}}. {@code data} is serialized
 * even when null, exactly like the pydantic model.
 *
 * @param code business code (Python default {@code 0}; most routers pass {@code 200})
 * @param message message (Python default {@code "ok"})
 * @param data payload, may be null
 * @param <T> payload type
 * @since 2026-12-18
 */
public record ResponseModel<T>(int code, String message, T data) {
    /** Default {@code code}. */
    public static final int DEFAULT_CODE = 0;

    /** Default {@code message}. */
    public static final String DEFAULT_MESSAGE = "ok";

    /**
     * Compact constructor: a null message falls back to {@code "ok"} like the pydantic default.
     */
    public ResponseModel {
        if (message == null) {
            message = DEFAULT_MESSAGE;
        }
    }

    /**
     * {@code ResponseModel()} with all defaults.
     *
     * @param <T> payload type
     * @return {@code {code: 0, message: "ok", data: null}}
     */
    public static <T> ResponseModel<T> empty() {
        return new ResponseModel<>(DEFAULT_CODE, DEFAULT_MESSAGE, null);
    }

    /**
     * {@code ResponseModel(code=code, message=message)} without data.
     *
     * @param code code
     * @param message message
     * @param <T> payload type
     * @return envelope with null data
     */
    public static <T> ResponseModel<T> of(int code, String message) {
        return new ResponseModel<>(code, message, null);
    }

    /**
     * {@code ResponseModel(code=200, message="success", data=data)}: the shape most routers return.
     *
     * @param data payload, may be null
     * @param <T> payload type
     * @return envelope
     */
    public static <T> ResponseModel<T> success(T data) {
        return new ResponseModel<>(200, "success", data);
    }

    /**
     * {@code ResponseModel(code=200, message="success")}.
     *
     * @param <T> payload type
     * @return envelope with null data
     */
    public static <T> ResponseModel<T> success() {
        return new ResponseModel<>(200, "success", null);
    }
}
