/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Port of the module-level functions of service/errors.py (design section 12): error code
 * normalization and the error code to HTTP status mapping.
 *
 * @since 2026-12-18
 */
public final class Errors {
    private static final int STATUS_MIN = 400;

    private static final int STATUS_MAX = 599;

    private static final int STATUS_INTERNAL = 500;

    private static final Map<String, Integer> HTTP_STATUS = new ConcurrentHashMap<>();

    static {
        HTTP_STATUS.put(ErrorCode.VALIDATION, 400);
        HTTP_STATUS.put(ErrorCode.NOT_FOUND, 404);
        HTTP_STATUS.put(ErrorCode.CONFLICT, 409);
        HTTP_STATUS.put(ErrorCode.IDEMPOTENT, 409);
        HTTP_STATUS.put(ErrorCode.LOCKED, 423);
        HTTP_STATUS.put(ErrorCode.TIMEOUT, 504);
        HTTP_STATUS.put(ErrorCode.INTERRUPTED, 499);
        HTTP_STATUS.put(ErrorCode.DEADLINE_EXCEEDED, 504);
        HTTP_STATUS.put(ErrorCode.DATABASE_UNAVAILABLE, 503);
        HTTP_STATUS.put(ErrorCode.REDIS_UNAVAILABLE, 503);
        HTTP_STATUS.put(ErrorCode.CACHE_UNAVAILABLE, 503);
        HTTP_STATUS.put(ErrorCode.LOCK_BACKEND_UNAVAILABLE, 503);
        HTTP_STATUS.put(ErrorCode.KUBERNETES_UNAVAILABLE, 503);
        HTTP_STATUS.put(ErrorCode.FORBIDDEN, 403);
        HTTP_STATUS.put(ErrorCode.INTERNAL, STATUS_INTERNAL);
    }

    private Errors() {
    }

    /**
     * Normalizes any exception into an error code: a {@link FrameworkError} yields its code, any
     * other exception {@code internal}.
     *
     * @param exc the exception
     * @return the error code
     */
    public static String exceptionCode(Throwable exc) {
        if (exc instanceof FrameworkError) {
            return ((FrameworkError) exc).code();
        }
        return ErrorCode.INTERNAL;
    }

    /**
     * Error code to HTTP status; unknown codes fail safe to 500.
     *
     * @param code error code
     * @return the HTTP status
     */
    public static int httpStatusFor(String code) {
        if (code == null) {
            return STATUS_INTERNAL;
        }
        return HTTP_STATUS.getOrDefault(code, STATUS_INTERNAL);
    }

    /**
     * Registers business error code to HTTP status mappings (the application-side extension
     * point). Applications may build {@code ResponseEnvelope(ok=false)} with custom codes (such as
     * {@code SCOPE_QUEUE_FULL}); the REST layer looks the status up through
     * {@link #httpStatusFor(String)}, and unregistered business codes fail safe to 500, so
     * applications register their codes at startup. Statuses must be within 400-599; entries are
     * applied in iteration order and the first invalid one aborts with the earlier ones kept.
     *
     * @param mapping code to status
     * @throws IllegalArgumentException for a status outside 400-599
     */
    public static void registerHttpStatus(Map<String, Integer> mapping) {
        for (Map.Entry<String, Integer> entry : mapping.entrySet()) {
            int status = entry.getValue();
            if (status < STATUS_MIN || status > STATUS_MAX) {
                throw new IllegalArgumentException(
                    "invalid http status " + status + " for code '" + entry.getKey() + "'");
            }
            HTTP_STATUS.put(entry.getKey(), status);
        }
    }
}
