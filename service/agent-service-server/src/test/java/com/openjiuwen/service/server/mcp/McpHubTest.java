/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SourceConfigs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Installs a package over HTTP from a hub on this machine, with the real downloads.
 *
 * @since 2026-12-28
 */
@Timeout(30)
class McpHubTest {

    @TempDir
    private Path root;

    private HttpServer server;
    private String address;
    private byte[] archive;
    private String checksum;

    @BeforeEach
    void setUp() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write("{\"package_type\":\"mcp\",\"integration\":{\"type\":\"remote-mcp\",\"file\":\"mcp.json\"}}"
                    .getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("mcp.json"));
            zip.write("{\"mcpServers\":{\"a\":{\"url\":\"https://a.test\"}}}".getBytes(StandardCharsets.UTF_8));
        }
        archive = bytes.toByteArray();
        checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        address = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            byte[] body = path.equals("/p.zip") ? archive : answer(path);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    void install_overHttp_checksUnpacksAndInstalls() throws IOException {
        assertThat(install().isSuccess()).isTrue();

        Path hub = ExtensionPaths.personal(root).mcpDirectory().resolve("mcp_hub");
        assertThat(hub.resolve("web/mcp.json")).exists();
        try (var entries = Files.list(hub)) {
            assertThat(entries).hasSize(1);
        }
    }

    @Test
    void install_changedArchive_isRefused() {
        checksum = PackageFiles.CHECKSUM;

        HandlerResult result = install();

        assertThat(result.getCode()).isEqualTo("MCP_INTERNAL");
        assertThat(ExtensionPaths.personal(root).mcpDirectory().resolve("mcp_hub")).isEmptyDirectory();
    }

    private HandlerResult install() {
        McpMarket market = new McpMarket(HubAccess.of(Map.of("TEAM_SKILLS_HUB_BASE_URL", address)::get),
                new ArtifactDownloads(), SourceConfigs.NONE, name -> null, request -> List.of());
        return market.answer(new E2ARequestContext("mcp.install", Map.of("id", "w1"), null, "r", "u", "web", false,
                Map.of()), ExtensionPaths.personal(root), Map.of());
    }

    private byte[] answer(String path) throws IOException {
        Map<String, Object> asset = new LinkedHashMap<>(Map.of("asset_id", "w1", "name", "web", "plugin_type",
                "agent-mcp", "public_latest_version", "1.0.0", "version", "1.0.0", "checksum_sha256", checksum,
                "download_url", address + "/p.zip"));
        Object data = path.endsWith("/plugins") ? Map.of("items", List.of(asset), "total", 1) : asset;
        return new ObjectMapper().writeValueAsBytes(Map.of("code", 200, "data", data));
    }
}
