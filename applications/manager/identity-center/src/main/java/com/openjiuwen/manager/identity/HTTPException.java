/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity;

import java.util.Map;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/**
 * Port of identity_center/app.py (the FastAPI {@code HTTPException(status_code, detail, headers)} raised by
 * every router and dependency of the app).
 *
 * <p>{@link ExceptionHandlers} renders it exactly like FastAPI: status {@code statusCode}, JSON body
 * {@code {"detail": detail}} and the extra headers. {@code detail} may be any JSON-serialisable value (string,
 * map, list); a {@code null} detail becomes the standard reason phrase of the status (Starlette behaviour). It
 * extends Spring's {@link ResponseStatusException}, so a plain {@code ResponseStatusException(status, reason)}
 * thrown by any handler is rendered the same way ({@code {"detail": reason}}).
 *
 * @since 2026-12-18
 */
public class HTTPException extends ResponseStatusException {
    private static final long serialVersionUID = 1L;

    /** Python 3.11 {@code http.HTTPStatus} phrases that differ from Spring's reason phrases. */
    private static final Map<Integer, String> PYTHON_PHRASES = Map.of(
            305, "Use Proxy",
            413, "Request Entity Too Large",
            414, "Request-URI Too Long",
            416, "Requested Range Not Satisfiable",
            418, "I'm a Teapot",
            422, "Unprocessable Entity",
            505, "HTTP Version Not Supported");

    private final int statusCode;
    private final transient Object detail;
    private final HttpHeaders headers;

    /**
     * Error with the default reason phrase as detail.
     *
     * @param statusCode HTTP status
     */
    public HTTPException(int statusCode) {
        this(statusCode, null, null, null);
    }

    /**
     * Error with a detail.
     *
     * @param statusCode HTTP status
     * @param detail JSON-serialisable detail (null means the reason phrase)
     */
    public HTTPException(int statusCode, Object detail) {
        this(statusCode, detail, null, null);
    }

    /**
     * Error with a detail and extra response headers.
     *
     * @param statusCode HTTP status
     * @param detail JSON-serialisable detail (null means the reason phrase)
     * @param headers extra response headers, may be null
     */
    public HTTPException(int statusCode, Object detail, Map<String, String> headers) {
        this(statusCode, detail, headers, null);
    }

    /**
     * Error with a detail, extra response headers and a cause (Python {@code raise ... from exc}).
     *
     * @param statusCode HTTP status
     * @param detail JSON-serialisable detail (null means the reason phrase)
     * @param headers extra response headers, may be null
     * @param cause cause, may be null
     */
    public HTTPException(int statusCode, Object detail, Map<String, String> headers, Throwable cause) {
        super(HttpStatusCode.valueOf(statusCode), reasonOf(statusCode, detail), cause);
        this.statusCode = statusCode;
        this.detail = detail == null ? phrase(statusCode) : detail;
        HttpHeaders copy = new HttpHeaders();
        if (headers != null) {
            headers.forEach(copy::set);
        }
        this.headers = copy;
    }

    /**
     * Standard reason phrase of a status (Python {@code http.HTTPStatus(code).phrase}).
     *
     * @param statusCode HTTP status
     * @return phrase, or empty for unknown codes
     */
    public static String phrase(int statusCode) {
        String python = PYTHON_PHRASES.get(statusCode);
        if (python != null) {
            return python;
        }
        HttpStatus status = HttpStatus.resolve(statusCode);
        return status == null ? "" : status.getReasonPhrase();
    }

    private static String reasonOf(int statusCode, Object detail) {
        if (detail == null) {
            return phrase(statusCode);
        }
        return detail instanceof String ? (String) detail : String.valueOf(detail);
    }

    /**
     * HTTP status code.
     *
     * @return status
     */
    public int statusCode() {
        return statusCode;
    }

    /**
     * Response detail ({@code {"detail": ...}}).
     *
     * @return detail, never null
     */
    public Object detail() {
        return detail;
    }

    @Override
    public HttpHeaders getHeaders() {
        return headers;
    }
}
