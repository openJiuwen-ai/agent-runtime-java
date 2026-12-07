/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.demo;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;

import org.apache.catalina.LifecycleException;
import org.apache.catalina.startup.Tomcat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-process MCP server speaking the streamable HTTP protocol through the official SDK
 * (server transport mirrors the SDK client used by Core), replacing the legacy simplified
 * JSON-RPC mock that no longer matches the upgraded MCP client.
 *
 * <p>Exposes a single {@code demo_echo} tool and records invocations for E2E assertions.</p>
 */
final class SdkStreamableMcpTestServer {
    private static final String SERVLET_NAME = "mcp-streamable";

    private static final String MCP_PATH = "/mcp";

    private final Tomcat tomcat;

    private final int port;

    private final Path baseDir;

    private final AtomicInteger toolCallCount;

    private final AtomicReference<String> lastToolCallText;

    private SdkStreamableMcpTestServer(Tomcat tomcat, int port, Path baseDir, AtomicInteger toolCallCount,
            AtomicReference<String> lastToolCallText) {
        this.tomcat = tomcat;
        this.port = port;
        this.baseDir = baseDir;
        this.toolCallCount = toolCallCount;
        this.lastToolCallText = lastToolCallText;
    }

    static SdkStreamableMcpTestServer start() {
        AtomicInteger toolCallCount = new AtomicInteger(0);
        AtomicReference<String> lastToolCallText = new AtomicReference<>();
        try {
            Path baseDir = Files.createTempDirectory("mcp-test-server-");
            Tomcat tomcat = new Tomcat();
            tomcat.setBaseDir(baseDir.toString());
            tomcat.getConnector().setPort(0);
            var context = tomcat.addContext("", baseDir.toString());
            var wrapper = Tomcat.addServlet(context, SERVLET_NAME,
                    streamableTransport(toolCallCount, lastToolCallText));
            wrapper.setAsyncSupported(true);
            context.addServletMappingDecoded(MCP_PATH, SERVLET_NAME);
            tomcat.start();
            return new SdkStreamableMcpTestServer(tomcat, tomcat.getConnector().getLocalPort(), baseDir,
                    toolCallCount, lastToolCallText);
        } catch (IOException | LifecycleException ex) {
            throw new IllegalStateException("Failed to start streamable MCP test server", ex);
        }
    }

    String endpoint() {
        return "http://127.0.0.1:" + port + MCP_PATH;
    }

    int toolCallCount() {
        return toolCallCount.get();
    }

    String lastToolCallText() {
        return lastToolCallText.get();
    }

    void stop() {
        try {
            tomcat.stop();
            tomcat.destroy();
        } catch (LifecycleException ex) {
            throw new IllegalStateException("Failed to stop streamable MCP test server", ex);
        } finally {
            deleteRecursively(baseDir);
        }
    }

    private static HttpServletStreamableServerTransportProvider streamableTransport(
            AtomicInteger toolCallCount, AtomicReference<String> lastToolCallText) {
        HttpServletStreamableServerTransportProvider transport =
                HttpServletStreamableServerTransportProvider.builder().mcpEndpoint(MCP_PATH).build();
        McpServer.sync(transport).serverInfo("demo-mcp-server", "1.0.0")
                .tools(McpServerFeatures.SyncToolSpecification.builder()
                        .tool(McpSchema.Tool.builder().name("demo_echo")
                                .description("Echo from demo MCP server")
                                .inputSchema(new McpSchema.JsonSchema("object",
                                        Map.of("text", Map.of("type", "string")), List.of("text"), null, null, null))
                                .build())
                        .callHandler((exchange, request) -> {
                            String text = String.valueOf(request.arguments().getOrDefault("text", ""));
                            toolCallCount.incrementAndGet();
                            lastToolCallText.set(text);
                            return new McpSchema.CallToolResult(
                                    List.of(new McpSchema.TextContent("demo_echo:" + text)), false, null, null);
                        })
                        .build())
                .build();
        return transport;
    }

    private static void deleteRecursively(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try {
            if (Files.isDirectory(path)) {
                try (var stream = Files.list(path)) {
                    stream.forEach(SdkStreamableMcpTestServer::deleteRecursively);
                }
            }
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // Best effort cleanup for test temp files.
        }
    }
}
