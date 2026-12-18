/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

/**
 * Port of manager_server/core/template/a2a_discovery.py {@code A2ADiscoveryError}.
 *
 * <p>Discovery failure with a stable error code (Python subclasses {@code ValueError}; the router renders
 * HTTP 400 {@code {"code": code, "message": summary}}). Codes: {@code DISCOVERY_URL_INVALID},
 * {@code DISCOVERY_BLOCKED}, {@code CARD_FETCH_FAILED}, {@code CARD_INVALID}, {@code DISCOVERY_LIMIT_REACHED},
 * {@code DISCOVERY_NOT_FOUND}.
 *
 * @since 2026-12-18
 */
public class A2ADiscoveryError extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final String summary;

    /**
     * Creates the error.
     *
     * @param code stable error code
     * @param summary human-readable summary (also the exception message)
     */
    public A2ADiscoveryError(String code, String summary) {
        super(summary);
        this.code = code;
        this.summary = summary;
    }

    /**
     * Creates the error with a cause (Python {@code raise ... from exc}).
     *
     * @param code stable error code
     * @param summary human-readable summary
     * @param cause underlying error
     */
    public A2ADiscoveryError(String code, String summary, Throwable cause) {
        super(summary, cause);
        this.code = code;
        this.summary = summary;
    }

    /**
     * Returns the stable error code.
     *
     * @return code
     */
    public String getCode() {
        return code;
    }

    /**
     * Returns the summary.
     *
     * @return summary
     */
    public String getSummary() {
        return summary;
    }

    /**
     * Python attribute-style accessor of the code.
     *
     * @return code
     */
    public String code() {
        return code;
    }

    /**
     * Python attribute-style accessor of the summary.
     *
     * @return summary
     */
    public String summary() {
        return summary;
    }
}
