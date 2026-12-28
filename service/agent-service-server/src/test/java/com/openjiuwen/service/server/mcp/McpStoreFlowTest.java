/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.SourceConfigs;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * Covers the store and the connections together: installation, connect, detail page and removal of one package.
 *
 * @since 2026-12-28
 */
@Timeout(30)
class McpStoreFlowTest {

    private static final Map<String, Object> NAME = Map.of("name", "amap");
    private static final Map<String, Object> ASSET = Map.of("id", "a1");
    private static final Map<String, Object> PRESET = Map.of("name", "crm", "transport", "http", "url",
            "https://crm.test");

    @TempDir
    private Path dataRoot;
    private McpPackageFixture fixture;

    @BeforeEach
    void setUp() {
        PackageFiles.FakeHub hub = new PackageFiles.FakeHub().add("a1", "amap");
        fixture = new McpPackageFixture(dataRoot, new McpMarket(hub, source -> hub, SourceConfigs.NONE, name -> null,
                request -> List.of(PRESET), ArtifactDownloads::unpack, Runnable::run, Clock.systemUTC()));
        when(fixture.connections.connect(any(), any())).thenReturn(List.of(new McpToolInfo("search", "Searches")));
        when(fixture.connections.tools("", "amap")).thenReturn(List.of(new McpToolInfo("search", "Searches")));
    }

    @Test
    void installThenConnect_asksForTheTokenOnce() {
        Map<String, Object> installed = fixture.ok("mcp.install", ASSET);
        assertThat(McpPackageFixture.map(installed.get("item"))).containsEntry("name", "amap")
                .containsEntry("installed", true);
        assertThat(McpPackageFixture.map(installed.get("connect"))).containsEntry("type", "credentials_required")
                .containsEntry("required_tokens", List.of("MAP_KEY"));

        fixture.ok("mcp.save_credentials", Map.of("name", "amap", "tokens", Map.of("MAP_KEY", "k")));

        assertThat(fixture.ok("mcp.connect", NAME)).containsEntry("type", "connected");
        assertThat(McpPackageFixture.map(fixture.ok("mcp.install", ASSET).get("connect")))
                .containsEntry("type", "connected");
    }

    @Test
    void show_connectedPackage_listsItsTools() {
        connect();

        assertThat(McpPackageFixture.map(fixture.ok("mcp.show", ASSET).get("item")))
                .containsEntry("connection_state", "connected")
                .containsEntry("tools", List.of(Map.of("name", "search", "description", "Searches")));

        fixture.ok("mcp.disconnect", NAME);
        assertThat(McpPackageFixture.map(fixture.ok("mcp.show", ASSET).get("item")))
                .containsEntry("connection_state", "disconnected").containsEntry("tools", List.of());
    }

    @Test
    void uninstall_byAssetId_leavesNothing() {
        connect();
        assertThat(fixture.ok("mcp.uninstall", Map.of("id", "a1", "source_id", "other"))).containsEntry("applied",
                false);

        assertThat(fixture.ok("mcp.uninstall", ASSET)).isEqualTo(Map.of("type", "uninstalled", "applied", true,
                "results", List.of(Map.of("id", "a1", "package_name", "amap", "source", "hub", "ok", true))));

        Path directory = fixture.paths.mcpDirectory();
        assertThat(directory.resolve("mcp_hub/amap")).doesNotExist();
        assertThat(fixture.skills("amap")).doesNotExist();
        assertThat(new McpCredentialStore(directory).load("amap")).isEmpty();
        assertThat(fixture.ok("mcp.uninstall", ASSET).toString()).contains("MCP_NOT_FOUND");
    }

    @Test
    void connect_localProgramATenantHas_isRefusedAndStaysInstalled() throws Exception {
        PackageFiles.stdio(fixture.tenant.mcpDirectory().resolve("mcp_hub/amap"));

        assertThat(fixture.callAsTenant("mcp.connect", NAME).getCode()).isEqualTo("MCP_BAD_REQUEST");

        assertThat(Files.exists(fixture.tenant.mcpDirectory().resolve("mcp_hub/amap/manifest.json"))).isTrue();
        verify(fixture.connections, never()).connect(any(), any());
    }

    @Test
    void preset_ownServerOfTheSameName_isShownOnlyWhenAskedFor() throws Exception {
        // Given: the user registered the name before the administrator did.
        Files.createDirectories(fixture.tenant.mcpDirectory());
        Files.writeString(fixture.tenant.mcpDirectory().resolve("state.json"), """
                {"mcp":{"crm":{"transport":"http","url":"https://own.test","state":"registered"}}}""");

        // When, then
        assertThat(shown(Map.of("id", "crm"))).containsEntry("source", "enterprise");
        for (String source : List.of("hub", "local", "customize", "custom")) {
            assertThat(shown(Map.of("id", "crm", "source", source))).as(source)
                    .containsEntry("url", "https://own.test");
        }

        // And: the own server can be removed, the preset cannot.
        assertThat(uninstalled("crm")).containsEntry("ok", true).containsEntry("source", "local");
        assertThat(uninstalled("crm")).isEqualTo(Map.of("id", "crm", "package_name", "crm", "source", "enterprise",
                "ok", false, "code", "MCP_BUILTIN_NOT_REMOVABLE", "error",
                "enterprise connector cannot be removed"));
    }

    @Test
    void register_nameOfAPreset_isAConflictForItsTenantOnly() {
        Map<String, Object> server = Map.of("name", "crm", "transport", "http", "url", "https://own.test");

        HandlerResult result = fixture.callAsTenant("mcp.register_custom", server);

        assertThat(result.getCode()).isEqualTo("MCP_NAME_CONFLICT");
        assertThat(result.getMessage()).isEqualTo("MCP name 'crm' conflicts with an enterprise preset connector; "
                + "choose a different name");
        assertThat(fixture.call("mcp.register_custom", server).isSuccess()).isTrue();
    }

    private Map<String, Object> shown(Map<String, Object> params) {
        HandlerResult result = fixture.callAsTenant("mcp.show", params);
        assertThat(result.isSuccess()).as(result.getMessage()).isTrue();
        return McpPackageFixture.map(result.getResult().get("item"));
    }

    private Map<String, Object> uninstalled(String id) {
        List<?> results = (List<?>) fixture.callAsTenant("mcp.uninstall", Map.of("id", id)).getResult()
                .get("results");
        return McpPackageFixture.map(results.get(0));
    }

    private void connect() {
        fixture.ok("mcp.install", ASSET);
        fixture.ok("mcp.save_credentials", Map.of("name", "amap", "tokens", Map.of("MAP_KEY", "k")));
        fixture.ok("mcp.connect", NAME);
    }
}
