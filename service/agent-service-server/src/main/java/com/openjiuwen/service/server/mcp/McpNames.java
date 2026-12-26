/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import java.nio.charset.StandardCharsets;

/**
 * The rule for the name of a custom MCP server, the one of the Python kernel: the name is one path component.
 *
 * <p>It may contain characters a function name must not have; the adapter maps it for the model.
 *
 * @since 2026-12-23
 */
final class McpNames {

    /** File name limit of common file systems minus the suffix {@code .json}, as in the Python kernel. */
    private static final int MAX_BYTES = 250;

    private McpNames() {
    }

    /**
     * Checks a name given by a caller.
     *
     * @param value the parameter
     * @param missing text of the failure when there is no name
     * @return the name without surrounding white space
     * @throws McpRequestException when it is missing or not one path component
     */
    static String require(Object value, String missing) {
        String name = value == null ? "" : String.valueOf(value).strip();
        if (name.isEmpty()) {
            throw McpRequestException.badRequest(missing);
        }
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw McpRequestException.badRequest("mcp name must be at most " + MAX_BYTES + " bytes");
        }
        if (!isPathSafe(name)) {
            throw McpRequestException.badRequest("mcp name contains invalid path characters");
        }
        return name;
    }

    /**
     * Tells whether a name is safe as one path component. Control characters are refused too: names are logged.
     *
     * @param name the name
     * @return true when it is safe
     */
    static boolean isPathSafe(String name) {
        return !name.isEmpty() && !".".equals(name) && !"..".equals(name)
                && name.getBytes(StandardCharsets.UTF_8).length <= MAX_BYTES
                && name.chars().noneMatch(c -> c == '/' || c == '\\' || c == ':' || Character.isISOControl(c));
    }
}
