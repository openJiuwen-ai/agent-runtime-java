/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.e2a.bridge.HandlerResult;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * An {@code mcp.*} request that ends with a failure the WebUI knows.
 *
 * @since 2026-12-23
 */
final class McpRequestException extends RuntimeException {

    /** A parameter is missing or not acceptable. */
    static final String BAD_REQUEST = "MCP_BAD_REQUEST";

    /** The user registered no server of that name. */
    static final String NOT_FOUND = "MCP_NOT_FOUND";

    /** Something failed that the user cannot correct in the request. */
    static final String INTERNAL = "MCP_INTERNAL";

    private static final long serialVersionUID = 1L;

    private final String type;
    private final String code;
    private final String name;

    /**
     * Creates the failure.
     *
     * @param type value of the answer's {@code type}
     * @param code code the WebUI knows
     * @param message text for the user
     * @param name server the failure is about, may be {@code null}
     */
    McpRequestException(String type, String code, String message, String name) {
        super(message);
        this.type = type;
        this.code = code;
        this.name = name;
    }

    /**
     * Creates a failure for an unacceptable parameter.
     *
     * @param message text for the user
     * @return the failure
     */
    static McpRequestException badRequest(String message) {
        return new McpRequestException("bad_request", BAD_REQUEST, message, null);
    }

    /**
     * Returns the code the WebUI knows.
     *
     * @return the code the WebUI knows
     */
    String code() {
        return code;
    }

    /**
     * Returns the answer of the request.
     *
     * @return the answer of the request
     */
    HandlerResult toResult() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("type", type);
        if (name != null) {
            details.put("name", name);
        }
        return HandlerResult.fail(code, getMessage(), details);
    }
}
