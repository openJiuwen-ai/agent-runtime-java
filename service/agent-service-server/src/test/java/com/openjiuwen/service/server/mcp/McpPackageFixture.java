/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpConnections;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.agent.TenantKey;
import com.openjiuwen.service.server.extension.ExtensionPathResolver;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Packages on disk and a request handler with mocked connections, store, login and programs.
 *
 * @since 2026-12-28
 */
final class McpPackageFixture {
    static final String TOKEN_SCHEMA = """
            {"title":"T","description":"D","docUrl":"https://d","docLabel":"L","oauthDocUrl":"javascript:alert(1)",
             "fields":[{"key":"KEY","label":"Key","type":"password","required":true,"placeholder":"",
                        "label_en":"x"},{"key":"OPTIONAL","label":"O"}]}""";

    private static final Logger LOGGER = LoggerFactory.getLogger(McpPackageFixture.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    final Map<String, String> environment = new HashMap<>();
    final McpConnections connections = mock(McpConnections.class);
    final McpMarket market;
    final McpOAuth oauth = mock(McpOAuth.class);
    final McpCliDriver driver = mock(McpCliDriver.class);
    final McpPackagePrograms.Drivers drivers = mock(McpPackagePrograms.Drivers.class);

    /** Time the login waits measure, in nanoseconds; it passes only when a test says so. */
    final AtomicLong time = new AtomicLong();
    final ExtensionPaths paths;
    final ExtensionPaths tenant;
    final McpPackageConnections packaged;
    final McpRequestHandler handler;

    McpPackageFixture(Path dataRoot) {
        this(dataRoot, mock(McpMarket.class));
    }

    McpPackageFixture(Path dataRoot, McpMarket market) {
        this.market = market;
        paths = ExtensionPaths.personal(dataRoot);
        tenant = ExtensionPaths.enterprise(dataRoot, TenantKey.of("g", "b", "u"));
        McpPackageLoginWait loginWait = new McpPackageLoginWait(Duration.ofMillis(1), time::get);
        packaged = new McpPackageConnections(connections, oauth, environment::get,
                new McpPackagePrograms(drivers, loginWait), loginWait);
        handler = new McpRequestHandler(new ExtensionPathResolver(dataRoot), environment::get, connections, market,
                packaged, oauth);
    }

    /**
     * Writes a package of the hub; {@code files} are pairs of a path and a content.
     *
     * @param paths directories of the user who gets the package
     * @param root name of the package root, such as {@code mcp_hub} or {@code mcp_local}
     * @param id directory name of the package
     * @param manifest members of the manifest after the package type, without the outer braces
     * @param files path relative to the package and content of each file, by turns
     * @return real path of the package directory
     * @throws IOException if a file of the package cannot be written
     */
    static Path write(ExtensionPaths paths, String root, String id, String manifest, String... files)
            throws IOException {
        Path directory = paths.mcpDirectory().resolve(root).resolve(id);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("manifest.json"), "{\"package_type\":\"mcp\"," + manifest + "}");
        for (int i = 0; i < files.length; i += 2) {
            Path file = directory.resolve(files[i]);
            Files.createDirectories(file.getParent());
            Files.writeString(file, files[i + 1]);
        }
        return directory.toRealPath();
    }

    /**
     * A local program that needs KEY and brings a skill.
     *
     * @param owner directories of the user who gets the package
     * @return real path of the package directory
     * @throws IOException if a file of the package cannot be written
     */
    Path tokenPackage(ExtensionPaths owner) throws IOException {
        return write(owner, "mcp_hub", "amap", "\"integration\":{\"type\":\"stdio-mcp\",\"file\":\"mcp.json\"},"
                + "\"credentials\":{\"type\":\"token\",\"file\":\"token-schema.json\"},"
                + "\"skills\":[{\"dir\":\"skills\"}]",
                "mcp.json", """
                        {"mcpServers":{"x":{"command":"npx","args":["-y","maps"],"env":{"KEY":"${KEY}"},
                        "timeout":7}}}""",
                "token-schema.json", TOKEN_SCHEMA,
                "skills/guide/SKILL.md", "run @skills/connector-amap/run.js. See @skills/connector-amap2 and"
                        + " @skills/connector-amap.",
                "skills/guide/run.js", "1");
    }

    /**
     * A remote server; {@code credentials} is a manifest fragment, possibly empty.
     *
     * @param owner directories of the user who gets the package
     * @param id directory name of the package
     * @param credentials manifest fragment that ends with a comma, or an empty text for a package without credentials
     * @param server JSON object that describes the server in {@code mcp.json}
     * @return real path of the package directory
     * @throws IOException if a file of the package cannot be written
     */
    Path remotePackage(ExtensionPaths owner, String id, String credentials, String server) throws IOException {
        return write(owner, "mcp_hub", id, credentials
                + "\"integration\":{\"type\":\"remote-mcp\",\"file\":\"mcp.json\"}",
                "mcp.json", "{\"mcpServers\":{\"x\":" + server + "}}");
    }

    HandlerResult call(String method, Map<String, Object> params) {
        return handler.handle(new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of()));
    }

    HandlerResult callAsTenant(String method, Map<String, Object> params) {
        return handler.handle(new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of(),
                new E2ARequestContext.TenantIdentity("g", "b", "u")));
    }

    Map<String, Object> ok(String method, Map<String, Object> params) {
        HandlerResult result = call(method, params);
        assertThat(result.isSuccess()).as(method + " " + result.getCode() + " " + result.getMessage()).isTrue();
        return result.getResult();
    }

    FutureTask<HandlerResult> start(String method, Map<String, Object> params) {
        return startThread("test-" + method, () -> call(method, params));
    }

    /**
     * Runs a call in a thread of its own, which ends with the call.
     *
     * @param name name of the thread
     * @param work call to run
     * @return pending answer of the call
     */
    static FutureTask<HandlerResult> startThread(String name, Callable<HandlerResult> work) {
        FutureTask<HandlerResult> task = new FutureTask<>(work);
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1),
                runnable -> newThread(runnable, name));
        pool.execute(task);
        // The call still runs to its end; only the thread does not wait for more work.
        pool.shutdown();
        return task;
    }

    private static Thread newThread(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setUncaughtExceptionHandler(
                (failed, cause) -> LOGGER.error("Thread {} of a test failed", failed.getName(), cause));
        return thread;
    }

    JsonNode record(String name) throws IOException {
        Path file = paths.mcpDirectory().resolve("state.json");
        return Files.exists(file) ? MAPPER.readTree(file.toFile()).path("mcp").path(name)
                : MAPPER.missingNode();
    }

    Path skills(String name) {
        return paths.mcpDirectory().resolve("skills").resolve(name);
    }

    McpServerSpec server(String name) {
        List<McpServerSpec> servers = packaged.servers(paths, List.of(name));
        assertThat(servers).hasSize(1);
        return servers.get(0);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }
}
