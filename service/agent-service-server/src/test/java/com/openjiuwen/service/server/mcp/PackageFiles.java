/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Connector packages and a hub in memory for the tests of the store.
 *
 * @since 2026-12-28
 */
final class PackageFiles {
    static final String CHECKSUM = "a".repeat(64);
    static final byte[] ICON = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PackageFiles() {
    }

    /**
     * Writes a package with one stdio server, an icon and two skills.
     *
     * @param directory root of the package, created when missing
     * @return the given root of the package
     * @throws IOException if a file of the package cannot be written
     */
    static Path stdio(Path directory) throws IOException {
        Files.createDirectories(directory.resolve("skills/plan"));
        Files.createDirectories(directory.resolve("skills/walk"));
        Files.writeString(directory.resolve("skills/plan/SKILL.md"), "---\ndescription: \"Plans a trip\"\n---\n");
        Files.writeString(directory.resolve("skills/walk/SKILL.md"), "no front matter");
        Files.write(directory.resolve("icon.png"), ICON);
        Files.writeString(directory.resolve("mcp.json"), "{\"mcpServers\":{\"maps\":{\"command\":\"npx\","
                + "\"args\":[\"-y\",\"maps\"],\"env\":{\"MAP_KEY\":\"${MAP_KEY}\"}}}}");
        Files.writeString(directory.resolve("tokens.json"), "{\"MAP_KEY\":{\"label\":\"Key\"}}");
        return manifest(directory, Map.of("integration", Map.of("type", "stdio-mcp", "file", "mcp.json"),
                "credentials", Map.of("type", "token", "file", "tokens.json"), "icon", "icon.png", "version", "1.0.0",
                "name", "Maps", "display_name", Map.of("zh", "高德地图", "en", "AMap"), "display_description",
                Map.of("zh", "地点搜索", "en", "Place search"), "examples", Map.of("zh", List.of("示例")), "skills",
                List.of(Map.of("dir", "skills"))));
    }

    /**
     * Writes a manifest with some fields.
     *
     * @param directory root of the package, created when missing
     * @param fields fields of the manifest besides the package type, which they can replace
     * @return the given root of the package
     * @throws IOException if the directory or the manifest cannot be written
     */
    static Path manifest(Path directory, Map<String, Object> fields) throws IOException {
        Files.createDirectories(directory);
        Map<String, Object> manifest = new LinkedHashMap<>(Map.of("package_type", "mcp"));
        manifest.putAll(fields);
        MAPPER.writeValue(directory.resolve("manifest.json").toFile(), manifest);
        return directory;
    }

    /** A hub that serves the assets it was given and remembers what was asked. */
    static class FakeHub implements McpHub {
        final List<Map<String, Object>> assets = new CopyOnWriteArrayList<>();
        final List<String> requests = new CopyOnWriteArrayList<>();
        volatile HubFailure failure;
        volatile Content content = PackageFiles::stdio;
        volatile String checksum = CHECKSUM;

        /** Content of the next package. */
        interface Content {
            /**
             * Writes the files the hub delivers for a download.
             *
             * @param directory empty directory that receives the files
             * @throws IOException if a file cannot be written, or to simulate a failed download
             */
            void write(Path directory) throws IOException;
        }

        FakeHub add(String id, String name) {
            return add(id, name, Map.of());
        }

        FakeHub add(String id, String name, Map<String, ?> more) {
            Map<String, Object> asset = new LinkedHashMap<>(Map.of("asset_id", id, "name", name, "plugin_type",
                    "agent-mcp", "public_latest_version", "1.0.0", "display_name", name, "short_desc", "about " + name,
                    "icon_uri", "/icons/" + name + ".png", "install_count", 5));
            asset.putAll(more);
            assets.add(asset);
            return this;
        }

        @Override
        public String baseUrl() {
            return "https://hub.test";
        }

        @Override
        public Map<String, Object> get(String path, Map<String, ?> query) {
            requests.add(path + "?" + query.get("search_keyword"));
            if (failure != null) {
                throw failure;
            }
            if (path.startsWith("/api/v1/artifacts/")) {
                Map<String, Object> artifact = new LinkedHashMap<>(assetOf(path.substring(18)));
                artifact.put("version", query.get("version"));
                artifact.put("download_url", "https://hub.test/p.zip?signature=secret");
                artifact.put("checksum_sha256", checksum);
                return artifact;
            }
            if (path.contains("/versions/")) {
                Map<String, Object> version = new LinkedHashMap<>(assetOf(path.split("/")[4]));
                version.put("version", path.split("/")[6]);
                version.put("detail_desc", "long text");
                return version;
            }
            String keyword = query.get("search_keyword") == null ? "" : String.valueOf(query.get("search_keyword"));
            List<Map<String, Object>> found = new ArrayList<>(assets.stream()
                    .filter(asset -> query.get("asset_id") == null
                            || asset.get("asset_id").equals(query.get("asset_id")))
                    .filter(asset -> asset.toString().contains(keyword)).toList());
            int page = Integer.parseInt(String.valueOf(query.get("page")));
            int from = Math.min((page - 1) * 100, found.size());
            return Map.of("items", found.subList(from, Math.min(from + 100, found.size())), "total", found.size());
        }

        private Map<String, Object> assetOf(String id) {
            return assets.stream().filter(asset -> asset.get("asset_id").equals(id)).findFirst()
                    .orElseThrow(() -> new HubFailure(HubFailure.NOT_FOUND, "SkillHub 资源不存在", 404, null));
        }

        @Override
        public void fetch(String url, String sha256, Path directory) throws IOException {
            requests.add("fetch");
            content.write(directory);
        }
    }
}
