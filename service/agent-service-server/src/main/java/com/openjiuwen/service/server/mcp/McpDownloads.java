/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import java.time.Clock;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Resolves a connector of one hub to its package and has it installed. The name is checked before the download and,
 * by the installer, again when the package takes its place.
 *
 * @since 2026-12-28
 */
final class McpDownloads {

    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");

    private final McpHub hub;
    private final McpHubCatalog catalog;
    private final McpInstaller installer;

    /**
     * Creates the downloads of one request.
     *
     * @param hub hub the packages come from
     * @param installer installer of the user
     * @param clock current time
     */
    McpDownloads(McpHub hub, McpInstaller installer, Clock clock) {
        this.hub = hub;
        this.catalog = new McpHubCatalog(hub, Runnable::run, clock);
        this.installer = installer;
    }

    /**
     * Installs the latest public version from the public hub, which must give a checksum.
     *
     * @param id asset id
     * @return the package id
     */
    String fromHub(String id) {
        McpHubAsset asset = catalog.asset(id);
        String sourceId = McpInstallLedger.DEFAULT_SOURCE;
        installer.requireAvailable(new McpInstaller.Origin(id, sourceId, asset.name(), asset.version(), "", 0));
        McpHubCatalog.Artifact artifact = catalog.artifact(id, asset.version());
        if (!artifact.name().equals(asset.name())) {
            throw McpRequestException.badRequest("Hub mcp artifact package name mismatch: expected '" + asset.name()
                    + "', got '" + artifact.name() + "'");
        }
        if (artifact.checksum().isEmpty()) {
            throw badChecksum();
        }
        return install(new McpInstaller.Origin(id, sourceId, asset.name(), artifact.version(), artifact.checksum(),
                asset.updateTime()), artifact);
    }

    /**
     * Installs a version from a configured source. As in the Python kernel, its checksum is optional.
     *
     * @param id asset id
     * @param sourceId source
     * @param version version the user saw
     * @param expected package name the user saw, may be empty
     * @param reserved names of the servers an administrator preset
     * @return the package id
     */
    String fromSource(String id, String sourceId, String version, String expected, Set<String> reserved) {
        if (!expected.isEmpty()) {
            requireNoPreset(expected, reserved);
            installer.requireAvailable(new McpInstaller.Origin(id, sourceId, expected, version, "", 0));
        }
        McpHubCatalog.Artifact artifact = catalog.artifact(id, version);
        if (!expected.isEmpty() && !artifact.name().isEmpty() && !expected.equals(artifact.name())) {
            throw McpRequestException.badRequest("package_name mismatch: expected '" + expected + "', got '"
                    + artifact.name() + "'");
        }
        String name = expected.isEmpty() ? artifact.name() : expected;
        if (name.isEmpty()) {
            // Without a name the preset servers could not be protected before the package is in place.
            throw McpRequestException.badRequest("Hub MCP package name is invalid");
        }
        requireNoPreset(name, reserved);
        McpInstaller.Origin origin = new McpInstaller.Origin(id, sourceId, name, version, artifact.checksum(), 0);
        installer.requireAvailable(origin);
        return install(origin, artifact);
    }

    private String install(McpInstaller.Origin origin, McpHubCatalog.Artifact artifact) {
        if (!artifact.checksum().isEmpty() && !SHA256.matcher(artifact.checksum()).matches()) {
            throw badChecksum();
        }
        return installer.install(origin, directory -> hub.fetch(artifact.url(), artifact.checksum(), directory));
    }

    private static HubFailure badChecksum() {
        return new HubFailure(HubFailure.CHECKSUM_MISMATCH,
                "Hub SHA-256 checksum must be a 64-character hexadecimal value", 0, null);
    }

    private static void requireNoPreset(String name, Set<String> reserved) {
        if (reserved.contains(name)) {
            throw new McpRequestException("bad_request", "MCP_NAME_CONFLICT", "MCP name '" + name
                    + "' conflicts with an enterprise preset connector; choose a different name", name);
        }
    }
}
