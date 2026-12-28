/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

/**
 * A file of the MCP directory that cannot be read or written.
 *
 * <p>The message is shown to the user, so it names the file only: the full path contains the tenant key.
 *
 * @since 2026-12-23
 */
final class McpStorageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the failure.
     *
     * @param message text without a path and without file content
     * @param cause the original failure, may be {@code null}
     */
    McpStorageException(String message, Throwable cause) {
        super(message, cause);
    }
}
