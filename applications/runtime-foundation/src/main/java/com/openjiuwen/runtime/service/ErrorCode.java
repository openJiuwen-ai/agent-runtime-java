/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.service;

/**
 * Port of service/errors.py (ErrorCode): error code constants (strings, serialized into
 * {@code ResponseEnvelope.error_code}).
 *
 * @since 2026-12-18
 */
public final class ErrorCode {
    /** Request validation failed (HTTP 400). */
    public static final String VALIDATION = "validation";

    /** Resource or route not found (HTTP 404). */
    public static final String NOT_FOUND = "not_found";

    /** Conflict (HTTP 409). */
    public static final String CONFLICT = "conflict";

    /** Idempotency conflict (HTTP 409). */
    public static final String IDEMPOTENT = "idempotent";

    /** Handler timeout (HTTP 504). */
    public static final String TIMEOUT = "timeout";

    /** Lock not acquired or lost (HTTP 423). */
    public static final String LOCKED = "locked";

    /** Internal error (HTTP 500). */
    public static final String INTERNAL = "internal";

    /** Interrupted (HTTP 499). */
    public static final String INTERRUPTED = "interrupted";

    /** Request deadline exceeded (HTTP 504). */
    public static final String DEADLINE_EXCEEDED = "deadline_exceeded";

    /** Database unavailable (HTTP 503). */
    public static final String DATABASE_UNAVAILABLE = "database_unavailable";

    /** Redis unavailable (HTTP 503). */
    public static final String REDIS_UNAVAILABLE = "redis_unavailable";

    /** Cache unavailable (HTTP 503). */
    public static final String CACHE_UNAVAILABLE = "cache_unavailable";

    /** Lock backend unavailable (HTTP 503). */
    public static final String LOCK_BACKEND_UNAVAILABLE = "lock_backend_unavailable";

    /** Kubernetes unavailable (HTTP 503). */
    public static final String KUBERNETES_UNAVAILABLE = "kubernetes_unavailable";

    /** Forbidden (HTTP 403). */
    public static final String FORBIDDEN = "forbidden";

    private ErrorCode() {
    }
}
