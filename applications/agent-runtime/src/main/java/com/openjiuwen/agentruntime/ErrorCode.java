/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

/**
 * Port of agent_runtime/errors.py (ErrorCode).
 *
 * <p>agent-runtime business error codes (strings serialized into {@code ResponseEnvelope.error_code}). Error code
 * contract, see HLD section 3.1 "error response body":
 * <ul>
 * <li>overload kinds (SCOPE_FULL / NO_POD_AVAILABLE) carry {@code retry_after} and are retryable;</li>
 * <li>STATE_UNAVAILABLE (503) is a connection-level failure of the state backend (Redis/DB), carries
 * {@code retry_after} and is retryable - unlike internal 500 (not retryable); LB/client retry semantics depend
 * on this distinction;</li>
 * <li>CONFIG_NOT_FOUND / VALIDATION are not retryable;</li>
 * <li>CONFIG_SYNC_BUSY (409) is a serialization rejection, retry later.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class ErrorCode {
    /** 503: scope full, fail fast immediately. */
    public static final String SCOPE_FULL = "SCOPE_FULL";

    /** 503: acquire failed (cap reached / deploy failed). */
    public static final String NO_POD_AVAILABLE = "NO_POD_AVAILABLE";

    /** 503: resolve found no matching configuration. */
    public static final String CONFIG_NOT_FOUND = "CONFIG_NOT_FOUND";

    /** 400: invalid parameters. */
    public static final String VALIDATION = "VALIDATION";

    /** 409: the previous configuration hot update has not finished. */
    public static final String CONFIG_SYNC_BUSY = "CONFIG_SYNC_BUSY";

    /** 503: connection-level failure of the state backend (Redis/DB). */
    public static final String STATE_UNAVAILABLE = "STATE_UNAVAILABLE";

    /** RM facade exception (SM route maps it to NO_POD_AVAILABLE). */
    public static final String MAX_PODS_REACHED = "MAX_PODS_REACHED";

    /** RM facade exception (SM route maps it to NO_POD_AVAILABLE). */
    public static final String DEPLOY_FAILED = "DEPLOY_FAILED";

    /** RM internal: new pods are cold-starting (not the max_pods cap). */
    public static final String PODS_STARTING_UP = "PODS_STARTING_UP";

    private ErrorCode() {
    }
}
