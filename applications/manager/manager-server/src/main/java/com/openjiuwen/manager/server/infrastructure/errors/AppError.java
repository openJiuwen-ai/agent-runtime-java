/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of manager_server/infrastructure/errors/app_error.py (class {@code AppError}).
 *
 * <p>Business exception with a stable error code. Rendered by {@link AppErrorModule} as
 * {@code {"detail": {"code": ..., "message": ..., <params>...}}} with {@link #statusCode()} (default 400). The
 * Python keyword arguments ({@code AppError(code, resource_id=rid)}) are the {@code params} map here. The
 * exception message ({@link #getMessage()}) is the English text, for logs and test assertions.
 *
 * @since 2026-12-18
 */
public class AppError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;

    private final int statusCode;

    private final Map<String, Object> params;

    /**
     * Error with status 400 and no parameters.
     *
     * @param code error code ({@link ErrorCodes})
     */
    public AppError(String code) {
        this(code, 400, null);
    }

    /**
     * Error with status 400.
     *
     * @param code error code ({@link ErrorCodes})
     * @param params interpolation parameters (Python keyword arguments)
     */
    public AppError(String code, Map<String, ?> params) {
        this(code, 400, params);
    }

    /**
     * Error without parameters.
     *
     * @param code error code ({@link ErrorCodes})
     * @param statusCode HTTP status
     */
    public AppError(String code, int statusCode) {
        this(code, statusCode, null);
    }

    /**
     * Full constructor.
     *
     * @param code error code ({@link ErrorCodes})
     * @param statusCode HTTP status
     * @param params interpolation parameters (Python {@code params} merged with keyword arguments)
     */
    public AppError(String code, int statusCode, Map<String, ?> params) {
        super(Catalog.formatErrorMessage(String.valueOf(code).strip(), "en", params));
        this.code = String.valueOf(code).strip();
        this.statusCode = statusCode;
        Map<String, Object> merged = new LinkedHashMap<>();
        if (params != null) {
            merged.putAll(params);
        }
        this.params = Collections.unmodifiableMap(merged);
    }

    /**
     * Stable error code.
     *
     * @return code
     */
    public String code() {
        return code;
    }

    /**
     * JavaBean alias of {@link #code()}.
     *
     * @return code
     */
    public String getCode() {
        return code;
    }

    /**
     * HTTP status of the rendered response.
     *
     * @return status code
     */
    public int statusCode() {
        return statusCode;
    }

    /**
     * JavaBean alias of {@link #statusCode()}.
     *
     * @return status code
     */
    public int getStatusCode() {
        return statusCode;
    }

    /**
     * Interpolation parameters (read-only, insertion order).
     *
     * @return params
     */
    public Map<String, Object> params() {
        return params;
    }

    /**
     * JavaBean alias of {@link #params()}.
     *
     * @return params
     */
    public Map<String, Object> getParams() {
        return params;
    }

    /**
     * Localized message.
     *
     * @param locale language
     * @return message in that language (with fallback)
     */
    public String message(String locale) {
        return Catalog.formatErrorMessage(code, locale, params);
    }

    /**
     * Response {@code detail} object: {@code code}, {@code message}, then every parameter whose key does not
     * collide (for frontend re-localization or debugging).
     *
     * @param locale language
     * @return detail map (insertion ordered)
     */
    public Map<String, Object> toDetail(String locale) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message(locale));
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            detail.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return detail;
    }
}
