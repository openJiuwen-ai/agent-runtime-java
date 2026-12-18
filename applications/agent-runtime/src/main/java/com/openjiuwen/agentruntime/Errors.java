/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of agent_runtime/errors.py (module-level constants and functions).
 *
 * <p>Business error code to HTTP status mapping (HLD section 3.1) and its registration into the framework
 * ({@code register_http_status}). VALIDATION reuses the lower-case framework code where needed; the upper-case
 * contract codes are registered here.
 *
 * @since 2026-12-18
 */
public final class Errors {
    /** Business error code to HTTP status (HLD section 3.1), in Python declaration order. */
    public static final Map<String, Integer> HTTP_STATUS_MAP;

    /**
     * Suggested retry interval (seconds) of overload responses. It used to live in the orchestrator next to the
     * queue wait parameters; since the 2026-09 scenario F fast-fail change it belongs to the error contract (the
     * default of the three overload kinds).
     */
    public static final int DEFAULT_RETRY_AFTER = 1;

    static {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put(ErrorCode.SCOPE_FULL, 503);
        map.put(ErrorCode.NO_POD_AVAILABLE, 503);
        map.put(ErrorCode.CONFIG_NOT_FOUND, 503);
        map.put(ErrorCode.VALIDATION, 400);
        map.put(ErrorCode.CONFIG_SYNC_BUSY, 409);
        map.put(ErrorCode.STATE_UNAVAILABLE, 503);
        map.put(ErrorCode.MAX_PODS_REACHED, 503);
        map.put(ErrorCode.DEPLOY_FAILED, 503);
        map.put(ErrorCode.PODS_STARTING_UP, 503);
        HTTP_STATUS_MAP = Collections.unmodifiableMap(map);
    }

    private Errors() {
    }

    /**
     * Registers the HTTP status of the business error codes into the framework (idempotent; called once at
     * startup).
     */
    public static void registerCodes() {
        com.openjiuwen.runtime.service.Errors.registerHttpStatus(HTTP_STATUS_MAP);
    }
}
