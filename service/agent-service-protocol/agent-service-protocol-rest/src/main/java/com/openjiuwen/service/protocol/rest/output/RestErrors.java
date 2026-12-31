/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.rest.output;

import com.openjiuwen.service.protocol.rest.codec.ProtocolDecodeException;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;

import java.util.concurrent.TimeoutException;

/**
 * Public errors use fixed descriptions. Engine and codec exceptions may include private details.
 *
 * @since 0.1.6
 */
public final class RestErrors {
    private RestErrors() {
    }

    /**
     * Maps a failure to a public error without exposing the underlying exception.
     *
     * @param cause failure to translate
     * @return error suitable for delivery to the caller
     */
    public static RuntimeError safe(Throwable cause) {
        if (cause instanceof EngineRequestException request) {
            return safe(request.getError().code());
        }
        if (cause instanceof ProtocolDecodeException) {
            return safe(RuntimeErrorCode.INVALID_INPUT);
        }
        return safe(cause instanceof TimeoutException ? "TIMEOUT" : RuntimeErrorCode.EXECUTION_FAILED);
    }

    /**
     * Creates a request failure with a safe public description.
     *
     * @param code public error code
     * @return exception carrying the public error
     */
    public static EngineRequestException failure(String code) {
        return new EngineRequestException(safe(code));
    }

    /**
     * Looks up a public error description by code.
     *
     * @param code public error code
     * @return public error with the standard description for the code
     */
    public static RuntimeError safe(String code) {
        return switch (code) {
            case RuntimeErrorCode.INVALID_INPUT -> RuntimeError.of(code, "Invalid request");
            case "UNAUTHENTICATED" -> RuntimeError.of(code, "Authentication required");
            case RuntimeErrorCode.TARGET_FORBIDDEN -> RuntimeError.of(code, "Access denied");
            case RuntimeErrorCode.UNKNOWN_AGENT, RuntimeErrorCode.GOAL_NOT_FOUND, RuntimeErrorCode.RUN_NOT_FOUND ->
                    RuntimeError.of(code, "Resource not found");
            case RuntimeErrorCode.GOAL_CLOSED -> RuntimeError.of(code, "Goal is closed");
            case RuntimeErrorCode.DUPLICATE_INPUT -> RuntimeError.of(code, "Input already submitted");
            case RuntimeErrorCode.EVENT_GAP -> RuntimeError.of(code, "Cursor unavailable. Read a fresh snapshot");
            case RuntimeErrorCode.OVERLOADED -> RuntimeError.of(code, "Capacity exceeded");
            case RuntimeErrorCode.UNSUPPORTED -> RuntimeError.of(code, "Unsupported operation");
            case "NOT_ACCEPTABLE" -> RuntimeError.of(code, "Unsupported response format");
            case "TIMEOUT" -> RuntimeError.of(code, "Timed out. Outcome unconfirmed");
            case "RESULT_LIMIT" -> RuntimeError.of(code, "Output limit exceeded");
            case "UNCONFIRMED" -> RuntimeError.of(code, "No confirmed outcome");
            default -> RuntimeError.of(RuntimeErrorCode.EXECUTION_FAILED, "Execution failed");
        };
    }

    /**
     * Maps a public error to its HTTP status.
     *
     * @param error public error to map
     * @return HTTP status associated with the error
     */
    public static int status(RuntimeError error) {
        return switch (error.code()) {
            case RuntimeErrorCode.INVALID_INPUT, RuntimeErrorCode.UNSUPPORTED -> 400;
            case "UNAUTHENTICATED" -> 401;
            case RuntimeErrorCode.TARGET_FORBIDDEN -> 403;
            case RuntimeErrorCode.UNKNOWN_AGENT, RuntimeErrorCode.GOAL_NOT_FOUND, RuntimeErrorCode.RUN_NOT_FOUND -> 404;
            case "NOT_ACCEPTABLE" -> 406;
            case RuntimeErrorCode.DUPLICATE_INPUT, RuntimeErrorCode.GOAL_CLOSED, RuntimeErrorCode.EVENT_GAP -> 409;
            case "TIMEOUT" -> 504;
            case RuntimeErrorCode.OVERLOADED -> 503;
            case "RESULT_LIMIT", "UNCONFIRMED" -> 502;
            default -> 500;
        };
    }
}
