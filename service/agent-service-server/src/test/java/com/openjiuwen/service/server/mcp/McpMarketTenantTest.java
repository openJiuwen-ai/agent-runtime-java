/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPaths;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Covers the store of a tenant: configured sources, preset servers and what a tenant must not do.
 *
 * @since 2026-12-28
 */
class McpMarketTenantTest {

    @TempDir
    private Path root;

    private final PackageFiles.FakeHub publicHub = new PackageFiles.FakeHub();
    private final PackageFiles.FakeHub corpHub = new PackageFiles.FakeHub();
    private final List<McpSources.Source> opened = new ArrayList<>();
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private final List<Map<String, Object>> presets = new ArrayList<>();
    private final Map<String, Map<String, Object>> custom = new LinkedHashMap<>();
    private final McpMarket market = new McpMarket(publicHub, source -> {
        opened.add(source);
        return "corp".equals(source.id()) ? corpHub : publicHub;
    }, request -> rows, Map.of("CORP_HUB", "https://corp.test")::get, request -> presets, ArtifactDownloads::unpack,
            Runnable::run, Clock.systemUTC());
    private ExtensionPaths paths;

    @BeforeEach
    void setUp() {
        paths = ExtensionPaths.enterprise(root, "t1");
        publicHub.add("a1", "amap");
        corpHub.add("c1", "crm").add("a1", "amap");
        rows.add(source("corp", Map.of("endpoint_ref", "env://CORP_HUB", "priority", 200, "options",
                Map.of("display_name", "Corp"), "download_policy", Map.of("allowed_hosts", List.of("Files.Corp.test"),
                        "max_bytes", 1000, "timeout_seconds", 5), "allow_insecure_http", true)));
    }

    @Test
    void sources_configuredAndDefault_areListedByPriority() {
        rows.add(source("corp", Map.of()));
        rows.add(source("Bad Id", Map.of()));
        rows.add(source("other", Map.of("provider_type", "unknown")));
        rows.add(source("unset", Map.of("endpoint_ref", "env://MISSING")));
        rows.add(Map.of("kind", "skill", "source_entry", Map.of("source_id", "skills")));

        assertThat(ok("mcp.sources.providers", Map.of()).get("providers")).isEqualTo(List.of(
                Map.of("source_id", "corp", "provider_type", "openjiuwen-hub", "display_name", "Corp", "enabled", true,
                        "priority", 200, "capabilities",
                        List.of("check_updates", "get_artifact", "get_detail", "search")),
                Map.of("source_id", "openjiuwen-hub", "provider_type", "openjiuwen-hub", "display_name",
                        "OpenJiuwen Hub", "enabled", true, "priority", 100, "capabilities",
                        List.of("check_updates", "get_artifact", "get_detail", "search"))));
    }

    @Test
    void list_source_readsOnlyThatHubAndMarksWhatIsInstalledFromIt() {
        assertThat(names(ok("mcp.list", Map.of("source_id", "corp")))).containsExactly("crm", "amap");
        assertThat(opened).last().satisfies(source -> {
            assertThat(source.endpoint()).isEqualTo("https://corp.test");
            assertThat(source.downloads().allowedHosts()).containsExactly("files.corp.test");
            assertThat(source.downloads().maxBytes()).isEqualTo(1000);
            assertThat(source.downloads().isInsecureHttpAllowed()).isTrue();
        });
        install("c1", "1.0.0", "crm");
        corpHub.assets.get(0).put("public_latest_version", "2.0.0");

        Map<String, Object> card = items(ok("mcp.list", Map.of("filter", "plaza", "source_id", "corp"))).get(0);
        assertThat(card).containsEntry("installed", true).containsEntry("version", "2.0.0")
                .containsEntry("installedVersion", "1.0.0").containsEntry("has_update", true)
                .containsEntry("source_id", "corp").containsEntry("integration_type", "stdio-mcp");
        assertThat(items(ok("mcp.list", Map.of("source_id", "openjiuwen-hub")))).singleElement()
                .satisfies(other -> assertThat(other).containsEntry("installed", false));
        assertThat(publicHub.requests).hasSize(1);
    }

    @Test
    void list_badRequestsAndFailingHub_areNotAnEmptyList() {
        assertThat(failure("mcp.list", Map.of())).isEqualTo("bad_request MCP_BAD_REQUEST source_id is required");
        assertThat(failure("mcp.list", Map.of("filter", "x"))).contains("filter must be hub or local");
        assertThat(failure("mcp.list", Map.of("source_id", "none")))
                .contains("connector source is not registered: none");
        corpHub.failure = new HubFailure(HubFailure.UNAVAILABLE, "down", 0, null);
        assertThat(failure("mcp.list", Map.of("source_id", "corp"))).isEqualTo("internal_error MCP_INTERNAL down");
    }

    @Test
    void install_source_needsVersionAndKeepsTheSource() {
        assertThat(failure("mcp.install", Map.of("id", "c1"))).contains("source_id is required");
        assertThat(failure("mcp.install", Map.of("id", "c1", "source_id", "corp")))
                .isEqualTo("install_failed MCP_BAD_REQUEST version_id is required");
        assertThat(failure("mcp.install", Map.of("id", "c1", "source_id", "corp", "version_id", "1", "package_name",
                "erp"))).contains("package_name mismatch: expected 'erp', got 'crm'");
        corpHub.checksum = "";
        install("c1", "3", "");
        assertThat(item(ok("mcp.show", Map.of("id", "c1", "source_id", "corp")))).containsEntry("version", "3")
                .containsEntry("source_id", "corp").containsEntry("installed", true);
        install("a1", "1.0.0", "amap");
        assertThat(failure("mcp.install", Map.of("id", "a1", "source_id", "openjiuwen-hub", "version_id", "1.0.0")))
                .contains("already installed from source corp");
    }

    @Test
    void show_remoteAsset_needsItsSource() {
        assertThat(item(ok("mcp.show", Map.of("id", "crm", "source_id", "corp")))).containsEntry("id", "c1")
                .containsEntry("source_id", "corp").containsEntry("installed", false);
        assertThat(failure("mcp.show", Map.of("id", "crm"))).contains("source_id is required");
    }

    @Test
    void presets_areShownMaskedAndProtectTheirName() throws Exception {
        presets.add(Map.of("name", "crm", "transport", "http", "url", "https://crm.test", "headers",
                Map.of("Authorization", "Bearer secret"), "timeout_s", 9));
        custom.put("crm", McpCards.card("crm", Map.of("url", "u"), "connected"));

        List<Map<String, Object>> mine = items(ok("mcp.list", Map.of("filter", "mine")));
        assertThat(mine).hasSize(2);
        assertThat(mine.get(0)).containsEntry("conflict_with_preset", true).containsEntry("id", "local__crm");
        assertThat(mine.get(1)).containsEntry("source", "enterprise").containsEntry("connection_state", "connected")
                .containsEntry("headers", Map.of("Authorization", "***")).containsEntry("editable", false)
                .containsEntry("transport", "streamable-http").containsEntry("description", "Enterprise preset MCP");
        assertThat(item(ok("mcp.show", Map.of("id", "crm")))).containsEntry("source", "enterprise");
        assertThat(failure("mcp.install", Map.of("id", "c1", "source_id", "corp", "version_id", "1")))
                .startsWith("install_failed MCP_NAME_CONFLICT");

        assertThat(market.isPreset(request("mcp.uninstall", Map.of()), "crm")).isTrue();
        assertThat(market.isPreset(request("mcp.uninstall", Map.of()), "erp")).isFalse();
        assertThat(market.isPreset(request("mcp.show", Map.of("id", "crm")), "crm")).isTrue();
        assertThat(market.isPreset(request("mcp.show", Map.of("id", "crm", "source", "customize")), "crm")).isFalse();
        assertThat(market.isPreset(new E2ARequestContext("mcp.uninstall", Map.of(), null, "r", "u", "web", false,
                Map.of()), "crm")).isFalse();

        PackageFiles.stdio(paths.mcpDirectory().resolve("mcp_hub/crm"));
        assertThat(item(ok("mcp.show", Map.of("id", "crm", "source", "hub")))).containsEntry("source", "hub");
    }

    @Test
    void card_stdioPackageOfATenant_isNeverShownConnected() throws Exception {
        PackageFiles.stdio(paths.mcpDirectory().resolve("mcp_local/own"));
        Files.writeString(paths.mcpDirectory().resolve("state.json"),
                "{\"mcp\":{\"own\":{\"state\":\"connected\"}}}");
        new McpCredentialStore(paths.mcpDirectory()).save("own", Map.of("MAP_KEY", "k"));

        assertThat(item(ok("mcp.show", Map.of("id", "own")))).containsEntry("connection_state", "disconnected");
    }

    @Test
    void importLocal_tenant_isRefusedWithoutLookingAtThePath() throws Exception {
        Path source = PackageFiles.stdio(root.resolve("own"));

        assertThat(failure("mcp.import_local", Map.of("path", source.toString())))
                .contains("not available in the enterprise edition");
        assertThat(Files.exists(paths.mcpDirectory())).isFalse();
    }

    private static Map<String, Object> source(String id, Map<String, Object> fields) {
        Map<String, Object> entry = new LinkedHashMap<>(Map.of("source_id", id, "provider_type", "openjiuwen-hub"));
        entry.putAll(fields);
        return Map.of("kind", "connector", "enabled", true, "source_entry", entry);
    }

    private void install(String id, String version, String name) {
        ok("mcp.install", Map.of("id", id, "source_id", "corp", "version_id", version, "package_name", name));
    }

    private HandlerResult call(String method, Map<String, Object> params) {
        return market.answer(request(method, params), paths, custom);
    }

    private static E2ARequestContext request(String method, Map<String, Object> params) {
        return new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of(),
                new E2ARequestContext.TenantIdentity("g", "b", "u"));
    }

    private Map<String, Object> ok(String method, Map<String, Object> params) {
        HandlerResult result = call(method, params);
        assertThat(result.isSuccess()).as("%s", result.getMessage()).isTrue();
        return result.getResult();
    }

    private String failure(String method, Map<String, Object> params) {
        HandlerResult result = call(method, params);
        assertThat(result.isSuccess()).isFalse();
        return result.getDetails().get("type") + " " + result.getCode() + " " + result.getMessage();
    }

    private static List<Object> names(Map<String, Object> answer) {
        return items(answer).stream().map(card -> card.get("name")).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> answer) {
        return (List<Map<String, Object>>) answer.get("items");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> item(Map<String, Object> answer) {
        return (Map<String, Object>) answer.get("item");
    }
}
