/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What the connector store needs from a hub: its public interface and its packages.
 *
 * @since 2026-12-28
 */
interface McpHub {

    /**
     * Returns the base address.
     *
     * @return the address without a slash at the end
     */
    String baseUrl();

    /**
     * Reads one resource.
     *
     * @param path path from {@code /api/v1} on, its segments percent-encoded
     * @param query query parameters
     * @return the object under {@code data}
     */
    Map<String, Object> get(String path, Map<String, ?> query);

    /**
     * Downloads a package and unpacks it.
     *
     * @param url address of the package
     * @param sha256 expected checksum, empty when unknown
     * @param directory empty directory for the content
     * @throws IOException when the files cannot be written
     */
    void fetch(String url, String sha256, Path directory) throws IOException;

    /**
     * Creates the access to a real hub.
     *
     * @param access reads the interface of the hub
     * @param downloads downloads packages
     * @param policy what a download is allowed to do, asked before each one
     * @return the hub
     */
    static McpHub of(HubAccess access, ArtifactDownloads downloads, Supplier<ArtifactDownloads.Policy> policy) {
        return new McpHub() {
            @Override
            public String baseUrl() {
                return access.baseUrl();
            }

            @Override
            public Map<String, Object> get(String path, Map<String, ?> query) {
                return access.get(path, query);
            }

            @Override
            public void fetch(String url, String sha256, Path directory) throws IOException {
                Path archive = downloads.download(url, Map.of(), sha256, policy.get(), directory.getParent());
                try {
                    ArtifactDownloads.unpack(archive, directory);
                } finally {
                    Files.deleteIfExists(archive);
                }
            }
        };
    }
}
