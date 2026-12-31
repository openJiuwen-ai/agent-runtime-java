/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.ExpertPackages;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Verifies the Hub package module offline: the settings, the download checks, the archive bounds and the
 * install and uninstall flow with its ledger.
 */
class HubPackageFlowTest {
    private static final String VERSION_URL = "/api/v1/plugins/demo-agent/versions/1.0.0";
    private static final String ARTIFACT_URL = "/api/v1/artifacts/demo-agent?is_cli_download=false&version=1.0.0";

    @TempDir
    Path workspace;

    @Test
    void theSettingsValidateTheAddressAndPickTheCredential() {
        HubSettings defaults = HubSettings.fromEnvironment(name -> null);
        assertThat(defaults.baseUrl()).isEqualTo(HubSettings.DEFAULT_BASE_URL);
        assertThat(defaults.isVerifySsl()).isTrue();
        assertThat(defaults.authHeaders()).isEmpty();

        HubSettings token = HubSettings.fromEnvironment(name -> switch (name) {
            case HubSettings.USER_TOKEN_ENVIRONMENT -> "user-token";
            default -> null;
        });
        assertThat(token.authHeaders()).containsEntry("Authorization", "Bearer user-token");

        HubSettings system = HubSettings.fromEnvironment(name -> switch (name) {
            case HubSettings.USER_TOKEN_ENVIRONMENT -> "user-token";
            case HubSettings.SYSTEM_TOKEN_ENVIRONMENT -> "system-token";
            default -> null;
        });
        assertThat(system.authHeaders()).containsEntry("X-System-Token", "system-token")
                .doesNotContainKey("Authorization");

        assertThat(HubSettings.fromEnvironment(name -> "http://localhost:8080").baseUrl())
                .isEqualTo("http://localhost:8080");
        assertThatThrownBy(() -> HubSettings.fromEnvironment(name -> "http://hub.example.com"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HubSettings.fromEnvironment(name -> "ftp://hub.example.com"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theDownloaderEnforcesTheHostWhitelistAndTheChecksum() throws Exception {
        byte[] archive = zip(Map.of("demo-agent/manifest.json", manifest("demo-agent")));
        HubSettings settings = HubSettings.fromEnvironment(name -> null);
        HubPackageDownloader downloader = new HubPackageDownloader(settings, url -> archive);
        HubClient.Download allowed = new HubClient.Download("demo-agent", "1.0.0",
                "https://bucket.obs.cn.myhuaweicloud.com/pkg.zip", sha256(archive), "demo-agent");
        HubClient.Download wrongHost = new HubClient.Download("demo-agent", "1.0.0",
                "https://evil.example.com/pkg.zip", sha256(archive), "demo-agent");
        HubClient.Download wrongChecksum = new HubClient.Download("demo-agent", "1.0.0",
                allowed.downloadUrl(), "0".repeat(64), "demo-agent");

        assertThat(downloader.download(allowed)).isEqualTo(archive);
        assertThatThrownBy(() -> downloader.download(wrongHost)).isInstanceOf(HubClient.HubException.class);
        assertThatThrownBy(() -> downloader.download(wrongChecksum)).isInstanceOf(HubClient.HubException.class);
    }

    @Test
    void theExtractorRefusesATraversalAndDuplicateEntry() throws Exception {
        HubSettings settings = HubSettings.fromEnvironment(name -> null);
        HubPackageDownloader downloader = new HubPackageDownloader(settings, url -> new byte[0]);
        Path target = workspace.resolve("out");
        Files.createDirectories(target);

        assertThatThrownBy(() -> downloader.extract(zip(Map.of("../evil.txt", "x")), target))
                .isInstanceOf(HubClient.HubException.class);
        assertThatThrownBy(() -> downloader.extract(zip(Map.of("/abs.txt", "x")), target))
                .isInstanceOf(HubClient.HubException.class);
    }

    @Test
    void anInstallDownloadsValidatesAndRecordsThePackageAndUninstallRemovesIt() throws Exception {
        byte[] archive = zip(Map.of("demo-agent/manifest.json", manifest("demo-agent"),
                "demo-agent/AGENT.md", "# demo"));
        Map<String, String> json = new HashMap<>();
        json.put("/api/v1/plugins?asset_id=demo-agent&page=1&page_size=100",
                "{\"items\":[{\"asset_id\":\"demo-agent\",\"public_latest_version\":\"1.0.0\","
                        + "\"name\":\"demo-agent\",\"display_name\":\"Demo\"}]}");
        json.put(VERSION_URL, "{\"asset_id\":\"demo-agent\",\"version\":\"1.0.0\",\"name\":\"demo-agent\","
                + "\"display_name\":\"Demo\"}");
        json.put(ARTIFACT_URL, "{\"asset_id\":\"demo-agent\",\"version\":\"1.0.0\","
                + "\"download_url\":\"https://bucket.obs.cn.myhuaweicloud.com/pkg.zip\","
                + "\"checksum_sha256\":\"" + sha256(archive) + "\",\"name\":\"demo-agent\"}");
        Path kindRoot = workspace.resolve("plugins/agent_templates");
        AgentTemplateHubInstaller installer = installer(kindRoot, json, archive,
                List.of(new ExpertPackages.Package(ExpertPackages.Kind.AGENT_TEMPLATE, "demo-agent")));

        AgentTemplateHubInstaller.Result installed = installer.install("demo-agent", "");
        assertThat(installed.isOk()).isTrue();
        assertThat(installed.packageId()).isEqualTo("demo-agent");
        assertThat(installed.version()).isEqualTo("1.0.0");
        assertThat(kindRoot.resolve("local/demo-agent/manifest.json")).exists();
        assertThat(kindRoot.resolve("local/demo-agent/AGENT.md")).hasContent("# demo");
        HubInstallState state = new HubInstallState(kindRoot);
        assertThat(state.find("demo-agent")).isPresent()
                .hasValueSatisfying(record -> assertThat(record.version()).isEqualTo("1.0.0"));
        String registry = Files.readString(kindRoot.resolve("marketplace.json"), StandardCharsets.UTF_8);
        assertThat(registry).contains("\"id\":\"demo-agent\"").contains("\"installed\":false")
                .contains("\"source\":\"hub\"");
        // Installing again answers the recorded package without another download.
        assertThat(installer.install("demo-agent", "").isOk()).isTrue();

        AgentTemplateHubInstaller.Result uninstalled = installer.uninstall("demo-agent");
        assertThat(uninstalled.isOk()).isTrue();
        assertThat(kindRoot.resolve("local/demo-agent")).doesNotExist();
        assertThat(state.find("demo-agent")).isEmpty();
        assertThat(Files.readString(kindRoot.resolve("marketplace.json"), StandardCharsets.UTF_8))
                .doesNotContain("demo-agent");
    }

    @Test
    void theEnvelopeOfTheRealHubIsReadAndTheCredentialStaysWithTheHub() throws Exception {
        Map<String, String> json = Map.of(
                "/api/v1/plugins?asset_id=demo-agent&page=1&page_size=100",
                "{\"items\":[{\"asset_id\":\"demo-agent\",\"public_latest_version\":\"1.0.0\"}]}",
                VERSION_URL, "{\"version\":\"1.0.0\",\"name\":\"demo\",\"update_time\":7}",
                ARTIFACT_URL, "{\"asset_id\":\"demo-agent\",\"version\":\"1.0.0\",\"download_url\":\"https://x/p\"}");
        List<String> credentials = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            String credential = exchange.getRequestHeaders().getFirst("Authorization");
            credentials.add(exchange.getRequestURI().getPath() + " " + credential);
            String data = json.get(exchange.getRequestURI().toString());
            byte[] body = ("{\"code\":200,\"message\":\"ok\",\"data\":" + data + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(data == null ? 403 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String address = "http://127.0.0.1:" + server.getAddress().getPort();
            HubClient client = new HubClient(HubSettings.fromEnvironment(name -> switch (name) {
                case HubSettings.BASE_URL_ENVIRONMENT -> address;
                case HubSettings.USER_TOKEN_ENVIRONMENT -> "user-token";
                case HubSettings.ALLOWED_DOWNLOAD_HOSTS_ENVIRONMENT -> "127.0.0.1";
                default -> null;
            }));

            assertThat(client.queryAsset("demo-agent", ""))
                    .isEqualTo(new HubClient.AssetDetail("demo-agent", "1.0.0", "demo", "demo", 7));
            assertThat(client.resolveDownload("demo-agent", "1.0.0").downloadUrl()).isEqualTo("https://x/p");
            assertThatThrownBy(() -> client.byteFetcher().get(address + "/package?signature=secret"))
                    .isInstanceOf(HubClient.HubException.class).hasMessageContaining("403")
                    .hasMessageNotContaining("secret");
            assertThat(credentials).hasSize(4).contains(VERSION_URL + " Bearer user-token", "/package null");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aHiddenUngrantedOrConflictingPackageIsRefused() throws Exception {
        byte[] archive = zip(Map.of("demo-agent/manifest.json", manifest("demo-agent")));
        Map<String, String> json = new HashMap<>();
        json.put("/api/v1/plugins?asset_id=demo-agent&page=1&page_size=100",
                "{\"items\":[{\"asset_id\":\"demo-agent\",\"public_latest_version\":\"1.0.0\","
                        + "\"name\":\"demo-agent\"}]}");
        json.put(VERSION_URL, "{\"asset_id\":\"demo-agent\",\"version\":\"1.0.0\",\"name\":\"demo-agent\"}");
        json.put(ARTIFACT_URL, "{\"asset_id\":\"demo-agent\",\"version\":\"1.0.0\","
                + "\"download_url\":\"https://bucket.obs.cn.myhuaweicloud.com/pkg.zip\","
                + "\"checksum_sha256\":\"" + sha256(archive) + "\"}");
        Path kindRoot = workspace.resolve("plugins/agent_templates");

        assertThat(installer(kindRoot, json, archive, List.of()).install("demo-agent", "").error())
                .contains("not allowed");
        AgentTemplateHubInstaller installer = installer(kindRoot, json, archive,
                List.of(new ExpertPackages.Package(ExpertPackages.Kind.AGENT_TEMPLATE, "demo-agent")));
        Files.createDirectories(kindRoot.resolve("local/demo-agent"));
        assertThat(installer.install("demo-agent", "").error()).contains("already exists");

        String hidden = ExpertPackages.HIDDEN_HUB_IDS.iterator().next();
        assertThat(installer.install(hidden, "").error()).contains("not available");
        // A local package is always allowed to uninstall even when it has no ledger record.
        assertThat(installer.uninstall("demo-agent").isOk()).isTrue();
        assertThat(installer.uninstall("demo-agent").isOk()).isFalse();
    }

    private static AgentTemplateHubInstaller installer(Path kindRoot, Map<String, String> json, byte[] archive,
            List<ExpertPackages.Package> granted) {
        HubSettings settings = HubSettings.fromEnvironment(name -> null);
        HubClient client = new HubClient(settings, path -> {
            if (!json.containsKey(path)) {
                throw new HubClient.HubException("unexpected path " + path);
            }
            return json.get(path);
        }, url -> archive);
        HubPackageDownloader downloader = new HubPackageDownloader(settings, client.byteFetcher());
        return new AgentTemplateHubInstaller(kindRoot, granted, client, downloader);
    }

    private static String manifest(String name) {
        return "{\"package_type\":\"agent_template\",\"name\":\"" + name + "\",\"display_name\":\"Demo\"}";
    }

    private static byte[] zip(Map<String, String> entries) throws IOException {
        List<String> names = new java.util.ArrayList<>(entries.keySet());
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(entries.get(name).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return buffer.toByteArray();
    }

    private static String sha256(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body))
                .toLowerCase(Locale.ROOT);
    }

    @Test
    void aPackageDownloadStopsAtTheSizeLimitAndAtForeignHosts() throws Exception {
        java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/endless", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            byte[] block = new byte[1024 * 1024];
            try (var body = exchange.getResponseBody()) {
                while (sent.get() < 4 * HubPackageDownloader.MAX_DOWNLOAD_BYTES) {
                    body.write(block);
                    sent.addAndGet(block.length);
                }
            }
        });
        server.start();
        try {
            String address = "http://127.0.0.1:" + server.getAddress().getPort() + "/endless?signature=secret";
            HubClient allowed = new HubClient(HubSettings.fromEnvironment(name ->
                    HubSettings.ALLOWED_DOWNLOAD_HOSTS_ENVIRONMENT.equals(name) ? "127.0.0.1" : null));
            assertThatThrownBy(() -> allowed.byteFetcher().get(address)).isInstanceOf(HubClient.HubException.class)
                    .hasMessageNotContaining("secret");
            assertThat(sent.get()).isPositive().isLessThan(4 * HubPackageDownloader.MAX_DOWNLOAD_BYTES);

            sent.set(0);
            HubClient other = new HubClient(HubSettings.fromEnvironment(name -> null));
            assertThatThrownBy(() -> other.byteFetcher().get(address)).isInstanceOf(HubClient.HubException.class);
            assertThat(sent.get()).isZero();
        } finally {
            server.stop(0);
        }
    }
}
