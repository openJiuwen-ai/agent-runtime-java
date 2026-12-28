/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

/**
 * A step of an OAuth login that failed.
 *
 * <p>The message is a fixed text, at most with a status number, so it is fit for the user and for the log. It never
 * contains an address, an answer of the server or the text of a transport exception.
 *
 * @since 2026-12-28
 */
final class McpOAuthException extends Exception {

    private static final long serialVersionUID = 1L;

    private final boolean isUnreachable;

    /**
     * Creates the failure for something the server or the package did wrong.
     *
     * @param message text for the user
     */
    McpOAuthException(String message) {
        this(message, false);
    }

    private McpOAuthException(String message, boolean isUnreachable) {
        super(message);
        this.isUnreachable = isUnreachable;
    }

    /**
     * Creates the failure for a request that got no complete answer.
     *
     * @return the failure
     */
    static McpOAuthException unreachable() {
        return new McpOAuthException("OAuth server cannot be reached", true);
    }

    /**
     * Tells whether the server gave no complete answer.
     *
     * @return true when another attempt may succeed without any change
     */
    boolean isUnreachable() {
        return isUnreachable;
    }
}
