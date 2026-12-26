/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterErrorCode;
import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterException;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

/**
 * Reads the failures of MCP clients. The clients of agent-core throw the original failure, the decorating client of
 * this runtime wraps it and gives interrupts and timeouts their own error codes.
 *
 * @since 2026-12-23
 */
final class McpClientErrors {
    private McpClientErrors() {
    }

    /**
     * Tells whether a call ended because its thread was interrupted. The decorating client does not set the flag of the
     * thread again, so the caller must.
     *
     * @param error the failure, may be {@code null}
     * @return whether an interrupt is the reason
     */
    static boolean isInterruption(Throwable error) {
        return hasCode(error, ExternalSvcAdapterErrorCode.MCP_RETRY_INTERRUPTED)
                || hasCause(error, InterruptedException.class);
    }

    /**
     * Tells whether a call ended because of its limit.
     *
     * @param error the failure, may be {@code null}
     * @return whether a limit is the reason
     */
    static boolean isTimeout(Throwable error) {
        return hasCode(error, ExternalSvcAdapterErrorCode.MCP_TIMEOUT) || hasCause(error, TimeoutException.class);
    }

    /**
     * Tells whether the connection itself failed, in contrast to an answer that reports an error.
     *
     * @param error the failure, may be {@code null}
     * @return whether the connection cannot be trusted any more
     */
    static boolean isConnectionLost(Throwable error) {
        return isInterruption(error) || isTimeout(error) || hasCause(error, IOException.class);
    }

    private static boolean hasCode(Throwable error, ExternalSvcAdapterErrorCode code) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ExternalSvcAdapterException external && external.getErrorCode() == code) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (type.isInstance(current)) {
                return true;
            }
        }
        return false;
    }
}
