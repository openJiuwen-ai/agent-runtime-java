/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpServerSpec;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Covers the way from selected names to connectable servers, including records another program damaged.
 *
 * @since 2026-12-23
 */
class McpServerCatalogTest {

    @TempDir
    private Path dataRoot;

    private ExtensionPaths paths;

    @BeforeEach
    void setUp() throws IOException {
        paths = ExtensionPaths.personal(dataRoot);
        Files.createDirectories(paths.mcpDirectory());
    }

    @Test
    void resolve_connectedServers_keepsOrderAndAppliesCredentials() throws IOException {
        // Given
        write("""
                {"mcp":{
                 "local":{"transport":"stdio","command":"${CMD}","args":["--key=${KEY}",3],"env":{"T":"${TOKEN}"},
                   "headers":{"X":"${UNUSED}"},"state":"connected","timeout_s":7},
                 "web":{"transport":"http","url":"https://h/mcp?part=${PART}",
                   "headers":{"Authorization":"Bearer ${TOKEN}"},
                   "env":{"X":"${UNUSED}"},"state":"connected"}}}""");
        new McpCredentialStore(paths.mcpDirectory()).save("local", Map.of("KEY", "a$1\\b", "TOKEN", ""));

        // When: a stored value wins over the environment, a blank one does not count.
        List<McpServerSpec> specs = catalog(Map.of("KEY", "env", "TOKEN", "t", "PART", "p"))
                .resolve(List.of("web", "local", " web "));

        // Then: neither the command nor fields of the other transport are resolved.
        assertThat(specs).containsExactly(
                new McpServerSpec("web", "streamable-http", "", List.of(), Map.of(), "https://h/mcp?part=p",
                        Map.of("Authorization", "Bearer t"), null),
                new McpServerSpec("local", "stdio", "${CMD}", List.of("--key=a$1\\b", "3"), Map.of("T", "t"), "",
                        Map.of(), Duration.ofSeconds(7)));
    }

    @Test
    void resolve_unusableServers_areDropped() throws IOException {
        write("""
                {"mcp":{
                 "registered":{"url":"u","state":"registered"},
                 "connecting":{"url":"u","state":"connecting"},
                 "missing":{"url":"u","headers":{"A":"${NOWHERE}"},"state":"connected"},
                 "empty":{"transport":"sse","state":"connected"},
                 "odd":{"transport":5,"url":{"a":1},"headers":"x","args":{},"state":["connected"]},
                 "pack":{"url":"u","state":"connected"},
                 "folder":{"transport":"stdio","command":"c","cwd":"/x","state":"connected"},
                 "nulls":{"transport":"stdio","command":"c","args":[null],"env":{"A":null},"timeout_s":"x",
                   "state":"connected"}}}""");
        Files.createDirectories(paths.mcpDirectory().resolve("mcp_local/pack"));

        List<McpServerSpec> specs = catalog(Map.of()).resolve(Arrays.asList("registered", "connecting", "missing",
                "empty", "odd", "pack", "folder", "nulls", "unknown", "../x\n", null));

        assertThat(specs).extracting(McpServerSpec::name).containsExactly("nulls");
        assertThat(specs.get(0).args()).containsExactly("");
    }

    @Test
    void resolve_noUsableFile_isEmpty() throws IOException {
        assertThat(catalog(Map.of()).resolve(List.of("a"))).isEmpty();
        assertThat(catalog(Map.of()).resolve(null)).isEmpty();

        write("{ damaged");

        assertThat(catalog(Map.of()).resolve(List.of("a"))).isEmpty();
    }

    @Test
    void resolve_tenant_usesStoredTokensOnlyAndNoStdio() throws IOException {
        // Given: the variable of the header exists in the process environment.
        paths = ExtensionPaths.enterprise(dataRoot, "tenant");
        Files.createDirectories(paths.mcpDirectory());
        write("""
                {"mcp":{
                 "web":{"url":"https://h","headers":{"X":"${API_KEY}"},"state":"connected"},
                 "tool":{"transport":"stdio","command":"c","state":"connected"},
                 "implicit":{"command":"c","state":"connected"}}}""");
        List<String> names = List.of("web", "tool", "implicit");
        McpServerCatalog catalog = catalog(Map.of("API_KEY", "operator-secret"));

        // When, then
        assertThat(catalog.resolve(names)).isEmpty();

        new McpCredentialStore(paths.mcpDirectory()).save("web", Map.of("API_KEY", "own"));
        assertThat(catalog.resolve(names)).singleElement()
                .satisfies(spec -> assertThat(spec.headers()).isEqualTo(Map.of("X", "own")));
    }

    private McpServerCatalog catalog(Map<String, String> environment) {
        return new McpServerCatalog(paths, environment::get);
    }

    private void write(String content) throws IOException {
        Files.writeString(paths.mcpDirectory().resolve("state.json"), content);
    }
}
