/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SourceConfigs;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Covers the store of the personal edition: list, detail, installation, import and removal.
 *
 * @since 2026-12-28
 */
@Timeout(30)
class McpMarketTest {
    @TempDir
    private Path root;

    private final PackageFiles.FakeHub hub = new PackageFiles.FakeHub();
    private final Map<String, Map<String, Object>> custom = new LinkedHashMap<>();
    private final McpMarket market = new McpMarket(hub, source -> hub, SourceConfigs.NONE, name -> null,
            request -> List.of(), ArtifactDownloads::unpack, Runnable::run, Clock.systemUTC());
    private ExtensionPaths paths;
    private Path directory;

    @BeforeEach
    void setUp() {
        paths = ExtensionPaths.personal(root);
        directory = paths.mcpDirectory();
        hub.add("a1", "amap", Map.of("category_name", "Lifestyle & Health")).add("h1", "harmonyos-mcp")
                .add("g1", "github");
    }

    @Test
    void install_hubPackage_isInstalledShownAndRecorded() throws IOException {
        assertThat(item(ok("mcp.install", Map.of("id", "a1")))).isEqualTo(Map.of("id", "a1", "name", "amap",
                "installed", true, "source", "hub", "source_id", "openjiuwen-hub"));

        for (String id : List.of("a1", "amap")) {
            assertThat(item(ok("mcp.show", Map.of("id", id)))).containsEntry("id", "a1")
                    .containsEntry("package_name", "amap").containsEntry("installed", true)
                    .containsEntry("version", "1.0.0").containsEntry("source", "hub")
                    .containsEntry("source_id", "openjiuwen-hub").containsEntry("connection_state", "disconnected")
                    .containsEntry("display_name", "高德地图").containsEntry("cli_spec_present", false)
                    .containsEntry("mcp_spec", Map.of("command", "npx", "args", List.of("-y", "maps"), "env",
                            Map.of("MAP_KEY", "***")))
                    .containsEntry("bundled_skills", List.of("plan", "walk")).containsEntry("skills",
                            List.of(Map.of("name", "plan", "description", "Plans a trip"),
                                    Map.of("name", "walk", "description", "")))
                    .containsEntry("examples", List.of("示例")).containsEntry("tools", List.of())
                    .hasEntrySatisfying("icon", icon -> assertThat(icon).asInstanceOf(InstanceOfAssertFactories.STRING)
                            .startsWith("data:image/png;base64,"));
        }
        assertThat(Files.readString(directory.resolve("hub_state.json"))).contains("\"asset_id\" : \"a1\"",
                "\"kind\" : \"mcp\"", "\"package_id\" : \"amap\"", PackageFiles.CHECKSUM);
        assertThat(names(directory.resolve("mcp_hub"))).containsExactly("amap");
    }

    @Test
    void install_again_answersWithoutDownload() {
        ok("mcp.install", Map.of("id", "a1"));
        hub.requests.clear();

        assertThat(item(ok("mcp.install", Map.of("id", "a1")))).containsEntry("name", "amap");
        assertThat(hub.requests).isEmpty();
    }

    @Test
    void install_badRequests_failWithTheTextsOfPython() {
        Map<String, Object> noId = new HashMap<>();
        noId.put("id", null);
        for (Map<String, Object> params : List.of(Map.<String, Object>of(), Map.<String, Object>of("id", ""), noId)) {
            assertThat(failure("mcp.install", params))
                    .isEqualTo("install_failed MCP_BAD_REQUEST Hub MCP asset id is required");
        }
        assertThat(failure("mcp.install", Map.of("id", "none")))
                .isEqualTo("install_failed MCP_INTERNAL SkillHub asset not found: none");
        hub.add("a2", "amap");
        ok("mcp.install", Map.of("id", "a1"));
        assertThat(failure("mcp.install", Map.of("id", "a2"))).isEqualTo("install_failed MCP_BAD_REQUEST "
                + "Hub mcp package id 'amap' is owned by another Hub asset");
        assertThat(item(ok("mcp.show", Map.of("id", "a1")))).containsEntry("installed", true);
    }

    @Test
    void install_takenOrUnsafeName_isRefusedBeforeTheDownload() throws IOException {
        PackageFiles.stdio(directory.resolve("mcp_builtins/github"));
        write("state.json", "{\"mcp\":{\"harmonyos-mcp\":{\"url\":\"u\",\"state\":\"registered\"}}}");
        hub.add("e1", "../evil").add("e2", ".hidden");

        assertThat(failure("mcp.install", Map.of("id", "g1"))).contains("conflicts with built-in: github");
        assertThat(failure("mcp.install", Map.of("id", "h1"))).startsWith("install_failed MCP_NAME_CONFLICT");
        for (String id : List.of("e1", "e2")) {
            assertThat(failure("mcp.install", Map.of("id", id))).contains("Hub MCP package name is invalid");
        }
        assertThat(hub.requests).doesNotContain("fetch");
    }

    @Test
    void install_refusedContent_leavesNothingBehind() throws IOException {
        List<PackageFiles.FakeHub.Content> contents = List.of(
                target -> Files.writeString(target.resolve("readme.txt"), "x"),
                target -> {
                    PackageFiles.stdio(target.resolve("a"));
                    PackageFiles.stdio(target.resolve("b"));
                },
                target -> PackageFiles.manifest(target, Map.of("integration", Map.of("type", "none"))),
                target -> Files.createSymbolicLink(PackageFiles.stdio(target).resolve("link"), root),
                target -> {
                    throw new IOException("disk full");
                });
        for (PackageFiles.FakeHub.Content content : contents) {
            hub.content = content;
            assertThat(failure("mcp.install", Map.of("id", "a1"))).startsWith("install_failed ")
                    .doesNotContain("disk full");
        }
        hub.checksum = "";
        assertThat(failure("mcp.install", Map.of("id", "a1"))).contains("checksum");
        assertThat(names(directory.resolve("mcp_hub"))).isEmpty();
        assertThat(directory.resolve("hub_state.json")).doesNotExist();
    }

    @Test
    void install_damagedLedger_isUndoneAndKeepsTheFile() throws IOException {
        write("hub_state.json", "{broken");

        assertThat(failure("mcp.install", Map.of("id", "a1"))).startsWith("install_failed MCP_INTERNAL");
        assertThat(names(directory.resolve("mcp_hub"))).isEmpty();
        assertThat(directory.resolve("hub_state.json")).hasContent("{broken");
    }

    @Test
    void install_packageInSubdirectoryWithNestedManifest_takesTheOuterOne() {
        hub.content = target -> {
            PackageFiles.stdio(target.resolve("maps-1.0"));
            Files.writeString(target.resolve("maps-1.0/skills/plan/manifest.json"), "{}");
        };

        ok("mcp.install", Map.of("id", "a1"));

        assertThat(directory.resolve("mcp_hub/amap/skills/plan/manifest.json")).exists();
    }

    @Test
    void install_sameAssetTwiceAtOnce_bothSucceedWithOnePackage() throws Exception {
        CyclicBarrier bothDownloaded = new CyclicBarrier(2);
        hub.content = target -> {
            PackageFiles.stdio(target);
            try {
                bothDownloaded.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                throw new IOException(e);
            }
        };
        FutureTask<HandlerResult> other = McpPackageFixture.startThread("second-install",
                () -> call("mcp.install", Map.of("id", "a1")));

        assertThat(call("mcp.install", Map.of("id", "a1")).isSuccess()).isTrue();
        assertThat(other.get(20, TimeUnit.SECONDS).isSuccess()).isTrue();
        assertThat(names(directory.resolve("mcp_hub"))).containsExactly("amap");
        assertThat(new McpInstallLedger(directory).entries()).hasSize(1);
    }

    @Test
    void remove_hubPackage_deletesFilesAndEntriesAndKeepsUnknownOnes() throws IOException {
        write("hub_state.json", "{\"future\":1,\"packages\":["
                + "{\"kind\":\"app\",\"asset_id\":\"x\",\"version\":\"1\"}]}");
        ok("mcp.install", Map.of("id", "a1"));
        McpPackage item = McpMarket.find(paths, "a1", "").orElseThrow();
        assertThat(McpMarket.find(paths, "a1", "corp")).isEmpty();

        market.remove(paths, item);

        assertThat(names(directory.resolve("mcp_hub"))).isEmpty();
        assertThat(Files.readString(directory.resolve("hub_state.json"))).contains("\"future\"", "\"app\"")
                .doesNotContain("amap");
        assertThat(item(ok("mcp.show", Map.of("id", "amap")))).containsEntry("installed", false)
                .containsEntry("id", "a1");
        ok("mcp.install", Map.of("id", "a1"));

        PackageFiles.stdio(directory.resolve("mcp_builtins/fix"));
        McpPackage builtin = McpMarket.find(paths, "fix", "").orElseThrow();
        assertThatThrownBy(() -> market.remove(paths, builtin)).hasMessage("builtin connector cannot be removed");
    }

    @Test
    void remove_unreadableState_changesNothingAndCanBeRepeated() throws IOException {
        ok("mcp.install", Map.of("id", "a1"));
        McpPackage item = McpMarket.find(paths, "a1", "").orElseThrow();
        write("state.json", "{broken");

        assertThatThrownBy(() -> market.remove(paths, item)).isInstanceOf(McpStorageException.class);

        assertThat(names(directory.resolve("mcp_hub"))).containsExactly("amap");
        assertThat(new McpInstallLedger(directory).entries()).hasSize(1);
        Files.delete(directory.resolve("state.json"));
        market.remove(paths, McpMarket.find(paths, "a1", "").orElseThrow());
        ok("mcp.install", Map.of("id", "a1"));
    }

    @Test
    void card_connectedByPythonWithoutReadableToken_isShownDisconnected() throws IOException {
        ok("mcp.install", Map.of("id", "a1"));
        write("state.json", "{\"mcp\":{\"amap\":{\"command\":\"npx\",\"state\":\"connected\"}}}");

        assertThat(item(ok("mcp.show", Map.of("id", "a1")))).containsEntry("connection_state", "disconnected");
        assertThat(items(ok("mcp.list", Map.of("filter", "mine")))).singleElement().satisfies(card ->
                assertThat(card).containsEntry("name", "amap").containsEntry("connection_state", "disconnected"));

        new McpCredentialStore(directory).save("amap", Map.of("MAP_KEY", "tok-secret"));
        Map<String, Object> shown = ok("mcp.show", Map.of("id", "a1"));
        assertThat(item(shown)).containsEntry("connection_state", "connected");
        assertThat(shown.toString()).doesNotContain("tok-secret");
    }

    @Test
    void card_connectedWithLogin_dependsOnTheStoredLogin() throws IOException {
        Path login = Files.createDirectories(directory.resolve("mcp_local/login"));
        Files.writeString(login.resolve("mcp.json"), "{\"mcpServers\":{\"a\":{\"url\":\"https://a.test\"}}}");
        PackageFiles.manifest(login, Map.of("integration", Map.of("type", "remote-mcp", "file", "mcp.json"),
                "credentials", Map.of("type", "oauth")));
        write("state.json", "{\"mcp\":{\"login\":{\"state\":\"connected\"}}}");
        assertThat(item(ok("mcp.show", Map.of("id", "login")))).containsEntry("connection_state", "disconnected");

        assertThat(stateWithLogin("", 1L)).isEqualTo("disconnected");
        assertThat(stateWithLogin("renew", 1L)).isEqualTo("connected");
        assertThat(stateWithLogin("", null)).isEqualTo("connected");
    }

    @Test
    void show_notInstalled_describesTheHubAsset() {
        assertThat(item(ok("mcp.show", Map.of("id", "github")))).containsEntry("name", "github")
                .containsEntry("installed", false).containsEntry("source", "hub")
                .containsEntry("connection_state", "disconnected").containsEntry("version", "1.0.0")
                .containsEntry("description", "long text").containsEntry("tools", List.of())
                .containsEntry("skills", List.of()).containsEntry("bundled_skills", List.of())
                .containsEntry("cli_spec_present", false).containsEntry("mcp_spec", null)
                .doesNotContainKey("source_id");
        assertThat(failure("mcp.show", Map.of("id", "canva")))
                .isEqualTo("internal_error MCP_INTERNAL SkillHub asset not found: canva");
        assertThat(failure("mcp.show", Map.of("id", "")))
                .isEqualTo("bad_request MCP_BAD_REQUEST mcp id or name is required");
    }

    @Test
    void list_store_mergesPackagesAndHub() {
        ok("mcp.install", Map.of("id", "a1"));

        Map<String, Object> answer = ok("mcp.list", Map.of("filter", "builtin"));

        assertThat(items(answer)).extracting(card -> card.get("name"))
                .containsExactly("harmonyos-mcp", "amap", "github");
        assertThat(items(answer).get(0)).containsKeys("id", "name", "package_name", "display_name", "description",
                "category", "integration_type", "connection_state", "has_bundled_skills", "icon", "source", "version",
                "tags", "tags_i18n", "display_name_i18n").containsEntry("installed", false);
        assertThat(items(answer).get(1)).containsKeys("id", "name", "package_name", "display_name",
                "display_name_i18n", "description", "description_i18n", "integration_type", "connection_state", "icon",
                "source", "version", "installedVersion", "editable", "update_time", "tags", "tags_i18n")
                .containsEntry("installed", true).containsEntry("has_bundled_skills", true)
                .containsEntry("install_count", 5).containsEntry("category", "Lifestyle & Health");
        assertThat(answer).doesNotContainKey("cache").containsEntry("degraded", false).containsEntry("total", 3);
        assertThat(answer.get("categories")).isEqualTo(List.of(Map.of("category", "", "count", 2),
                Map.of("category", "Lifestyle & Health", "count", 1)));
    }

    @Test
    void list_query_isCaseInsensitiveAndNeedsEveryWord() {
        ok("mcp.install", Map.of("id", "a1"));

        assertThat(found("AMAP")).containsExactly("amap");
        assertThat(found("高德 地图")).containsExactly("amap");
        assertThat(found("高德 github")).isEmpty();
        assertThat(found("!@#$%^&*()")).isEmpty();
    }

    @Test
    void list_filters_selectSortAndRefuseUnknownValues() {
        ok("mcp.install", Map.of("id", "a1"));

        assertThat(listed(Map.of("installed", false, "sort_by", "name", "order", "asc")))
                .containsExactly("github", "harmonyos-mcp");
        assertThat(listed(Map.of("category_id", "lifestyle-health"))).containsExactly("amap");
        assertThat(listed(Map.of("category", "other", "source", "hub,built_in", "page", 2, "page_size", 1)))
                .containsExactly("github");
        hub.add("o1", "office", Map.of("category_name", "Office Productivity"));
        assertThat(listed(Map.of("category_id", "office-productivity"))).containsExactly("office");
        assertThat(listed(Map.of("category", "Office Productivity"))).containsExactly("office");
        assertThat(failure("mcp.list", Map.of("source", List.of("x")))).contains("unsupported source: x");
        assertThat(failure("mcp.list", Map.of("sort_by", "hot"))).startsWith("bad_request MCP_BAD_REQUEST sort_by");
        assertThat(failure("mcp.list", Map.of("order", "up"))).contains("order must be asc or desc");
        assertThat(failure("mcp.list", Map.of("installed", "yes"))).contains("installed must be a boolean");
    }

    @Test
    void list_hubDown_showsPackagesAsDegraded() {
        ok("mcp.install", Map.of("id", "a1"));
        hub.failure = new HubFailure(HubFailure.UNAVAILABLE, "down", 0, null);

        Map<String, Object> answer = ok("mcp.list", Map.of("filter", "plaza"));

        assertThat(items(answer)).extracting(card -> card.get("name")).containsExactly("amap");
        assertThat(answer).containsEntry("degraded", true);
    }

    @Test
    void list_preferCache_carriesTheStateOfTheCache() {
        Map<String, Object> answer = ok("mcp.list", Map.of("filter", "builtin", "cache_mode", "prefer_cache"));

        assertThat(items(answer)).hasSize(3);
        assertThat(answer.get("cache")).asInstanceOf(InstanceOfAssertFactories.MAP)
                .containsKeys("complete", "has_more", "refreshing", "state", "total", "updated_at");
    }

    @Test
    void list_mine_hasConnectedAndImportedPackagesAndCustomServers() throws IOException {
        ok("mcp.install", Map.of("id", "a1"));
        ok("mcp.install", Map.of("id", "h1"));
        PackageFiles.stdio(directory.resolve("mcp_local/own"));
        write("state.json", "{\"mcp\":{\"amap\":{\"command\":\"npx\",\"state\":\"connected\"}}}");
        new McpCredentialStore(directory).save("amap", Map.of("MAP_KEY", "k"));
        custom.put("web", McpCards.card("web", Map.of("url", "u"), "disconnected"));

        Map<String, Object> answer = ok("mcp.list", Map.of("filter", "local", "cache_mode", "prefer_cache"));

        assertThat(items(answer)).extracting(card -> card.get("name")).containsExactly("amap", "own", "web");
        assertThat(items(answer).get(0)).containsEntry("connection_state", "connected").containsEntry("id", "a1");
        assertThat(answer).doesNotContainKey("cache");
    }

    @Test
    void importLocal_directoryAndArchive_areCopiedAndRegistered() throws IOException {
        assumeTrue(Files.getFileStore(root).supportsFileAttributeView("posix"),
                "POSIX permissions are required");
        Path source = PackageFiles.stdio(root.resolve("outside/own"));
        Files.setPosixFilePermissions(Files.writeString(source.resolve("run.sh"), ""),
                PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(ok("mcp.import_local", Map.of("path", source.getParent().toString())))
                .isEqualTo(Map.of("type", "imported", "id", "own", "package_name", "own"));
        assertThat(source).exists();
        assertThat(directory.resolve("mcp_local/own/run.sh")).isExecutable();
        assertThat(Files.readString(directory.resolve("state.json"))).contains("\"own\"", "\"registered\"");
        assertThat(failure("mcp.import_local", Map.of("path", source.toString())))
                .isEqualTo("bad_request MCP_BAD_REQUEST MCP package 'own' already exists");

        Path archive = root.resolve("flat.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write("{\"package_type\":\"mcp\",\"integration\":{\"type\":\"skill-only\"}}"
                    .getBytes(StandardCharsets.UTF_8));
        }
        assertThat(ok("mcp.import_local", Map.of("path", archive.toString()))).containsEntry("id", "flat");
        assertThat(names(directory.resolve("mcp_local"))).containsExactly("flat", "own");
        assertThat(new McpStateStore(directory).customServers()).isEmpty();
    }

    @Test
    void importLocal_unusablePath_isRefused() throws IOException {
        Path source = PackageFiles.stdio(root.resolve("linked"));
        Path link;
        try {
            Files.createSymbolicLink(source.resolve("passwd"), Path.of("/etc/hosts"));
            link = Files.createSymbolicLink(root.resolve("alias"), source);
        } catch (IOException | UnsupportedOperationException unsupported) {
            assumeTrue(false, "symbolic links are not available: " + unsupported.getMessage());
            return;
        }
        Files.createDirectories(root.resolve("empty"));

        assertThat(failure("mcp.import_local", Map.of())).contains("path is required");
        assertThat(failure("mcp.import_local", Map.of("path", "https://h/x.zip"))).contains("不支持 URL 协议");
        assertThat(failure("mcp.import_local", Map.of("path", "x/y"))).contains("仅支持绝对路径");
        assertThat(failure("mcp.import_local", Map.of("path", root.resolve("no").toString()))).contains("路径不存在");
        assertThat(failure("mcp.import_local", Map.of("path", link.toString()))).contains("不支持符号链接");
        assertThat(failure("mcp.import_local", Map.of("path", source.toString()))).contains("symbolic links");
        assertThat(failure("mcp.import_local", Map.of("path", root.resolve("empty").toString())))
                .contains("missing/corrupt manifest.json");
        assertThat(names(directory.resolve("mcp_local"))).isEmpty();
    }

    @Test
    void withConnect_outcome_isPartOfTheInstallation() {
        HandlerResult installed = call("mcp.install", Map.of("id", "a1"));

        assertThat(McpMarket.withConnect(installed, name -> HandlerResult.ok(Map.of("type", "connected", "name", name)))
                .getResult()).containsEntry("connect", Map.of("type", "connected", "name", "amap"));
        assertThat(McpMarket.withConnect(installed, name -> {
            throw new McpRequestException("connect_failed", "MCP_HTTP_ERROR", "no", name);
        }).getResult()).containsEntry("type", "installed").containsEntry("connect",
                Map.of("type", "connect_failed", "name", "amap", "code", "MCP_HTTP_ERROR", "error", "no"));
        HandlerResult failed = call("mcp.install", Map.of("id", "none"));
        assertThat(McpMarket.withConnect(failed, name -> null)).isSameAs(failed);
    }

    @Test
    void withTools_connectedPackage_getsItsTools() throws IOException {
        ok("mcp.install", Map.of("id", "a1"));
        HandlerResult disconnected = call("mcp.show", Map.of("id", "amap"));
        assertThat(McpMarket.withTools(disconnected, name -> null)).isSameAs(disconnected);
        write("state.json", "{\"mcp\":{\"amap\":{\"state\":\"connected\"}}}");
        new McpCredentialStore(directory).save("amap", Map.of("MAP_KEY", "k"));

        assertThat(item(McpMarket.withTools(call("mcp.show", Map.of("id", "a1")),
                name -> List.of(new McpToolInfo(name, "d"))).getResult()))
                .containsEntry("tools", List.of(Map.of("name", "amap", "description", "d")));
    }

    @Test
    void sources_personalEdition_areEmpty() {
        assertThat(ok("mcp.sources.providers", Map.of()))
                .isEqualTo(Map.of("type", "list", "providers", List.of()));
    }

    private Object stateWithLogin(String refreshToken, Long expiresAt) {
        McpOAuthStore store = new McpOAuthStore(directory);
        long now = System.currentTimeMillis();
        McpOAuthStore.Pending flow = new McpOAuthStore.Pending("login", null, "https://a.test", "c", "r", "s", "v",
                now, false);
        store.begin(flow);
        assertThat(store.finish(flow, new McpOAuthStore.Grant("c", "https://a.test", "https://t.test", "", "access",
                refreshToken, expiresAt, null), now)).isTrue();
        return item(ok("mcp.show", Map.of("id", "login"))).get("connection_state");
    }

    private HandlerResult call(String method, Map<String, Object> params) {
        return market.answer(new E2ARequestContext(method, params, null, "r", "u", "web", false, Map.of()), paths,
                custom);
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

    private List<Object> found(String query) {
        return listed(Map.of("filter", "builtin", "query", query));
    }

    private List<Object> listed(Map<String, Object> params) {
        return items(ok("mcp.list", params)).stream().map(card -> card.get("name")).toList();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> answer) {
        return (List<Map<String, Object>>) answer.get("items");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> item(Map<String, Object> answer) {
        return (Map<String, Object>) answer.get("item");
    }

    private void write(String file, String content) throws IOException {
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(file), content);
    }

    private static List<String> names(Path parent) throws IOException {
        if (Files.notExists(parent)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(parent)) {
            return entries.map(entry -> entry.getFileName().toString()).sorted().toList();
        }
    }
}
