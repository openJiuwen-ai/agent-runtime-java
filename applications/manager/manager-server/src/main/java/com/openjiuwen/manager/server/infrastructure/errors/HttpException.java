/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.infrastructure.errors;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;

/**
 * Port of manager_server/infrastructure/errors/app_error.py (FastAPI {@code HTTPException} as used by the
 * manager routers and guards).
 *
 * <p>Rendered by {@link AppErrorModule} exactly like FastAPI: status {@link #statusCode()}, body
 * {@code {"detail": <detail>}} and the extra {@link #headers()}. A {@code null} detail becomes the HTTP reason
 * phrase (Starlette default, e.g. {@code "Not Found"}). The detail may be a string, a map or a list.
 *
 * @since 2026-12-18
 */
public class HttpException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Python 3.11 {@code http.HTTPStatus} phrases that differ from Spring's {@link HttpStatus} reason phrases
     * (the Python service runs on 3.11, see {@code requires-python} and the deployment images).
     */
    private static final Map<Integer, String> PYTHON_PHRASES = Map.of(
        305, "Use Proxy",
        413, "Request Entity Too Large",
        414, "Request-URI Too Long",
        416, "Requested Range Not Satisfiable",
        418, "I'm a Teapot",
        422, "Unprocessable Entity",
        505, "HTTP Version Not Supported");

    /** Codes Spring knows but Python's {@code http.HTTPStatus} does not (no phrase in Python). */
    private static final int NOT_IN_PYTHON = 509;

    private final int statusCode;

    private final transient Object detail;

    private final Map<String, String> headers;

    /**
     * Exception whose detail is the reason phrase of the status.
     *
     * @param statusCode HTTP status
     */
    public HttpException(int statusCode) {
        this(statusCode, null, null);
    }

    /**
     * Exception with a detail.
     *
     * @param statusCode HTTP status
     * @param detail JSON-serializable detail; {@code null} uses the reason phrase
     */
    public HttpException(int statusCode, Object detail) {
        this(statusCode, detail, null);
    }

    /**
     * Exception with a detail and response headers.
     *
     * @param statusCode HTTP status
     * @param detail JSON-serializable detail; {@code null} uses the reason phrase
     * @param headers extra response headers (e.g. {@code WWW-Authenticate}); may be {@code null}
     */
    public HttpException(int statusCode, Object detail, Map<String, String> headers) {
        super(String.valueOf(detail != null ? detail : reasonPhrase(statusCode)));
        this.statusCode = statusCode;
        this.detail = detail != null ? detail : reasonPhrase(statusCode);
        this.headers = headers == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    /**
     * HTTP reason phrase of a status code (Python {@code http.HTTPStatus(code).phrase}).
     *
     * @param statusCode status
     * @return phrase, or an empty string for unknown codes
     */
    public static String reasonPhrase(int statusCode) {
        String python = PYTHON_PHRASES.get(statusCode);
        if (python != null) {
            return python;
        }
        if (statusCode == NOT_IN_PYTHON) {
            return "";
        }
        HttpStatus status = HttpStatus.resolve(statusCode);
        return status == null ? "" : status.getReasonPhrase();
    }

    /**
     * HTTP status.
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
     * Response detail.
     *
     * @return detail (never {@code null})
     */
    public Object detail() {
        return detail;
    }

    /**
     * JavaBean alias of {@link #detail()}.
     *
     * @return detail
     */
    public Object getDetail() {
        return detail;
    }

    /**
     * Extra response headers.
     *
     * @return read-only headers
     */
    public Map<String, String> headers() {
        return headers;
    }

    /**
     * JavaBean alias of {@link #headers()}.
     *
     * @return read-only headers
     */
    public Map<String, String> getHeaders() {
        return headers;
    }
}
