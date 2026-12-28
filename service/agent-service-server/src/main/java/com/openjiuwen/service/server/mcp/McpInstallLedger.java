/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The file {@code <mcp directory>/hub_state.json}: which package came from which asset of which source. Shared with the
 * Python kernel; entries and keys this class does not know are written back unchanged.
 *
 * <p>Changes are made under the lock of the directory, which the caller holds.
 *
 * @since 2026-12-28
 */
final class McpInstallLedger {

    /** Source of the packages of the public hub, also of older entries that name none. */
    static final String DEFAULT_SOURCE = "openjiuwen-hub";

    private static final Logger log = LoggerFactory.getLogger(McpInstallLedger.class);
    private static final String FILE = "hub_state.json";
    private static final String PACKAGES = "packages";
    private static final String KIND = "mcp";
    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE = new TypeReference<>() {
    };
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final Path file;

    /**
     * Opens the ledger of one user. Nothing is read or created yet.
     *
     * @param mcpDirectory MCP directory of the user
     */
    McpInstallLedger(Path mcpDirectory) {
        this.file = mcpDirectory.resolve(FILE);
    }

    /**
     * One installed package.
     *
     * @param assetId asset id in the source
     * @param packageId package id
     * @param sourceId source
     * @param version installed version
     * @param checksum SHA-256 of the archive, may be empty
     * @param installedAt time of the installation as ISO text
     * @param updateTime content time in Unix milliseconds, 0 when unknown
     */
    record Entry(String assetId, String packageId, String sourceId, String version, String checksum,
            String installedAt, long updateTime) {
    }

    /**
     * Reads the entries.
     *
     * @return the packages; empty when the file is missing or damaged
     */
    List<Entry> entries() {
        try {
            return packages(load()).stream().flatMap(entry -> entry(entry).stream()).toList();
        } catch (McpStorageException e) {
            log.warn("Installed connectors unknown: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * Adds an entry. Others of the same package or asset, whose files are gone, are replaced.
     *
     * @param entry the entry
     * @throws McpStorageException when the file cannot be read or written; it is then unchanged
     */
    void put(Entry entry) {
        Map<String, Object> root = load();
        List<Object> packages = new ArrayList<>(packages(root));
        packages.removeIf(old -> entry(old).filter(known -> known.packageId().equals(entry.packageId())
                || known.assetId().equals(entry.assetId()) && known.sourceId().equals(entry.sourceId())).isPresent());
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("asset_id", entry.assetId());
        stored.put("kind", KIND);
        stored.put("version", entry.version());
        stored.put("checksum_sha256", entry.checksum());
        stored.put("installed_at", entry.installedAt());
        stored.put("package_id", entry.packageId());
        stored.put("source_id", entry.sourceId());
        stored.put("update_time", entry.updateTime());
        packages.add(stored);
        packages.sort(Comparator.comparing(McpInstallLedger::key));
        root.put(PACKAGES, packages);
        write(root);
    }

    /**
     * Removes the entries of a package.
     *
     * @param packageId package id
     * @throws McpStorageException when the file cannot be read or written; it is then unchanged
     */
    void remove(String packageId) {
        Map<String, Object> root = load();
        List<Object> packages = new ArrayList<>(packages(root));
        if (packages.removeIf(old -> entry(old).filter(known -> known.packageId().equals(packageId)).isPresent())) {
            root.put(PACKAGES, packages);
            write(root);
        }
    }

    private static Optional<Entry> entry(Object value) {
        if (!(value instanceof Map<?, ?> stored)) {
            return Optional.empty();
        }
        // Entries written before there was a kind have the type of the hub instead.
        boolean isConnector = stored.get("kind") == null ? McpHubAsset.TYPE.equals(stored.get("plugin_type"))
                : KIND.equals(stored.get("kind"));
        String asset = McpServerDefinition.text(stored.get("asset_id"));
        String version = McpServerDefinition.text(stored.get("version"));
        if (!isConnector || asset.isEmpty() || version.isEmpty()) {
            return Optional.empty();
        }
        String packageId = McpServerDefinition.text(stored.get("package_id"));
        String source = McpServerDefinition.text(stored.get("source_id"));
        return Optional.of(new Entry(asset, packageId.isEmpty() ? asset : packageId,
                source.isEmpty() ? DEFAULT_SOURCE : source, version,
                McpServerDefinition.text(stored.get("checksum_sha256")),
                McpServerDefinition.text(stored.get("installed_at")),
                stored.get("update_time") instanceof Number time ? Math.max(0, time.longValue()) : 0));
    }

    private static String key(Object stored) {
        return entry(stored).map(entry -> entry.sourceId() + '\0' + entry.assetId()).orElse("");
    }

    private Map<String, Object> load() {
        Map<String, Object> root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), MAP_TYPE);
        } catch (NoSuchFileException e) {
            root = new LinkedHashMap<>(Map.of(PACKAGES, List.of()));
        } catch (IOException e) {
            throw new McpStorageException("Hub install ledger " + FILE + " is unreadable", e);
        }
        if (root == null || !(root.get(PACKAGES) instanceof Collection)) {
            throw new McpStorageException("Hub install ledger " + FILE + " has no package list", null);
        }
        return root;
    }

    private static Collection<?> packages(Map<String, Object> root) {
        return (Collection<?>) root.get(PACKAGES);
    }

    private void write(Map<String, Object> root) {
        try {
            McpFiles.replace(file, MAPPER.writeValueAsBytes(root));
        } catch (IOException e) {
            throw new McpStorageException("Cannot write the hub install ledger " + FILE, e);
        }
    }
}
