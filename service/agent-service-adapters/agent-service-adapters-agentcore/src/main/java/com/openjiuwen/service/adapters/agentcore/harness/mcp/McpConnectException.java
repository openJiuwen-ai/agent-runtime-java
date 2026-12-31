/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.util.Map;

/**
 * An MCP server that could not be connected.
 *
 * @since 2026-12-23
 */
public final class McpConnectException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String code;
    private final transient Map<String, Object> details;

    /**
     * Creates the failure.
     *
     * @param code code the WebUI knows, for example {@code MCP_UNREACHABLE}
     * @param message text without secrets
     * @param details further fields of the answer, for example {@code status} or {@code command}
     * @param cause the original failure, may be {@code null}
     */
    public McpConnectException(String code, String message, Map<String, Object> details, Throwable cause) {
        super(message, cause);
        this.code = code;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    /**
     * Returns the code the WebUI knows.
     *
     * @return the code the WebUI knows
     */
    public String code() {
        return code;
    }

    /**
     * Returns further fields of the answer, never {@code null}.
     *
     * @return further fields of the answer, never {@code null}
     */
    public Map<String, Object> details() {
        return details == null ? Map.of() : details;
    }
}
