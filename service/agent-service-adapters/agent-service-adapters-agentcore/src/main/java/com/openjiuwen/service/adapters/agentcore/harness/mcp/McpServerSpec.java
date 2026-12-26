/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.mcp;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * One MCP server ready to connect: every {@code ${VAR}} reference is already replaced by its value.
 *
 * <p>The record holds secrets. {@link #toString()} therefore prints only the name and the transport.
 *
 * @param name server name, unique within a scope; part of the tool names the model sees
 * @param transport one of {@link #STDIO}, {@link #SSE}, {@link #STREAMABLE_HTTP}
 * @param command program of a stdio server, empty otherwise
 * @param args arguments of a stdio server
 * @param env additional environment of a stdio server
 * @param url address of a remote server, empty otherwise
 * @param headers request headers of a remote server
 * @param timeout limit of one operation, {@code null} for the default
 * @since 2026-12-23
 */
public record McpServerSpec(String name, String transport, String command, List<String> args,
        Map<String, String> env, String url, Map<String, String> headers, Duration timeout) {

    /** Child process speaking MCP over its standard streams. */
    public static final String STDIO = "stdio";

    /** Remote server with the older event stream transport. */
    public static final String SSE = "sse";

    /** Remote server with the streamable HTTP transport. */
    public static final String STREAMABLE_HTTP = "streamable-http";

    public McpServerSpec {
        command = command == null ? "" : command;
        args = args == null ? List.of() : List.copyOf(args);
        env = env == null ? Map.of() : Map.copyOf(env);
        url = url == null ? "" : url;
        headers = headers == null ? Map.of() : Map.copyOf(headers);
    }

    @Override
    public String toString() {
        return "McpServerSpec[name=" + name + ", transport=" + transport + "]";
    }
}
