/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Turns the names of MCP servers and tools into parts of a function name.
 *
 * <p>Agent-core shows the model {@code mcp_<server>_<tool>} without checking it. Model providers accept only ASCII
 * letters, digits, {@code _} and {@code -}, at most 64 of them, and refuse the whole request because of one other name.
 * MCP allows more, and a user may call a server anything.
 *
 * @since 2026-12-23
 */
final class McpFunctionNames {
    /** Longest server part; a longer name is shortened. It leaves at least 19 characters for the tool. */
    private static final int SERVER_LIMIT = 40;
    private static final int FUNCTION_LIMIT = 64;
    private static final int HASH_LENGTH = 6;
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern INVALID_RUN = Pattern.compile("[^A-Za-z0-9_-]+");

    private McpFunctionNames() {
    }

    /**
     * Returns the server part.
     *
     * @param name name the user gave the server
     * @return the name itself when it fits
     */
    static String server(String name) {
        return fit(name, SERVER_LIMIT);
    }

    /**
     * Returns the tool part.
     *
     * @param serverPart result of {@link #server(String)}
     * @param name name the server gave the tool
     * @return the name itself when the whole function name fits
     */
    static String tool(String serverPart, String name) {
        return fit(name, FUNCTION_LIMIT - "mcp__".length() - serverPart.length());
    }

    /**
     * Shortens and cleans a name that does not fit. The added hash of the original keeps {@code a.b} and {@code a b}
     * apart, and depends on the name only, so that names in an old conversation stay valid after a restart.
     *
     * @param name the name to fit
     * @param limit the maximum length of the name
     * @return the name shortened and cleaned to fit the limit
     */
    private static String fit(String name, int limit) {
        if (name.length() <= limit && VALID.matcher(name).matches()) {
            return name;
        }
        String clean = INVALID_RUN.matcher(name).replaceAll("_");
        String start = clean.substring(0, Math.min(clean.length(), limit - HASH_LENGTH - 1));
        return start + "_" + hash(name);
    }

    private static String hash(String name) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, HASH_LENGTH);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is part of every Java platform", error);
        }
    }
}
