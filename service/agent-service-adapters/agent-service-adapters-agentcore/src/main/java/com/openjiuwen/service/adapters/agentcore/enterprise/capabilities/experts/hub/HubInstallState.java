/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * The provenance ledger of the packages installed from the Hub (port of the Python
 * {@code HubInstallStateStore}).
 *
 * <p>The ledger is {@code hub_state.json} in the root of the package kind, with the shape
 * {@code {"packages": [{asset_id, kind, version, checksum_sha256, installed_at, package_id, source_id,
 * update_time}]}}. A package is looked up by asset id, or by the package id it was installed as. A
 * read-modify-write runs under a file lock so the Gateway and the AgentServer can share the file, and the
 * file is replaced atomically.
 *
 * @since 2026-12-23
 */
public final class HubInstallState {

    /** Default source id of the packages that come from the Hub. */
    public static final String DEFAULT_SOURCE_ID = "openjiuwen-hub";

    /** One record of the ledger. */
    public record Record(String assetId, String kind, String version, String checksumSha256, String installedAt,
            String packageId, String sourceId, long updateTime) {
    }

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final long LOCK_TIMEOUT_MILLIS = 5_000;

    private final Path kindRoot;

    /**
     * Creates the ledger of one package kind.
     *
     * @param kindRoot the root directory of one package kind, such as {@code plugins/agent_templates}
     */
    public HubInstallState(Path kindRoot) {
        this.kindRoot = kindRoot.toAbsolutePath().normalize();
    }

    /**
     * Returns the ledger file.
     *
     * @return the ledger file
     */
    public Path path() {
        return kindRoot.resolve("hub_state.json");
    }

    /**
     * Finds the record of one asset or package.
     *
     * @param assetOrPackageId the asset id or the package id
     * @return the record, empty when the ledger has none or cannot be read
     */
    public Optional<Record> find(String assetOrPackageId) {
        String wanted = assetOrPackageId == null ? "" : assetOrPackageId.strip();
        for (Record record : read()) {
            if (record.assetId().equals(wanted) || record.packageId().equals(wanted)) {
                return Optional.of(record);
            }
        }
        return Optional.empty();
    }

    /**
     * Reads the ledger.
     *
     * @return every record of the ledger; an unreadable file reads as empty, as in Python
     */
    public List<Record> read() {
        Path file = path();
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            Map<String, Object> payload = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
            List<Record> records = new ArrayList<>();
            if (payload.get("packages") instanceof List<?> packages) {
                for (Object item : packages) {
                    if (item instanceof Map<?, ?> values) {
                        Record record = record(values);
                        if (record != null) {
                            records.add(record);
                        }
                    }
                }
            }
            return records;
        } catch (IOException | RuntimeException error) {
            return List.of();
        }
    }

    /**
     * Adds or replaces the record of an installed package, under the file lock.
     *
     * @param record the record to store, keyed by source id and asset id
     * @throws IllegalStateException when the ledger cannot be written
     */
    public void put(Record record) {
        try {
            Files.createDirectories(kindRoot);
            Path lockFile = path().resolveSibling(path().getFileName() + ".lock");
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE)) {
                FileLock lock = channel.lock();
                try {
                    Map<String, Record> byKey = new LinkedHashMap<>();
                    for (Record existing : read()) {
                        byKey.put(existing.sourceId() + "\0" + existing.assetId(), existing);
                    }
                    byKey.put(record.sourceId() + "\0" + record.assetId(), record);
                    write(List.copyOf(byKey.values()));
                } finally {
                    lock.release();
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Hub install ledger cannot be written: " + path(), error);
        }
    }

    /**
     * Removes the record of one asset, under the file lock.
     *
     * @param assetOrPackageId the asset id or the package id
     * @return whether a record was removed
     */
    public boolean remove(String assetOrPackageId) {
        String wanted = assetOrPackageId == null ? "" : assetOrPackageId.strip();
        try {
            Files.createDirectories(kindRoot);
            Path lockFile = path().resolveSibling(path().getFileName() + ".lock");
            try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE)) {
                FileLock lock = channel.lock();
                try {
                    List<Record> kept = new ArrayList<>();
                    boolean isRemoved = false;
                    for (Record record : read()) {
                        if (record.assetId().equals(wanted) || record.packageId().equals(wanted)) {
                            isRemoved = true;
                        } else {
                            kept.add(record);
                        }
                    }
                    if (isRemoved) {
                        write(kept);
                    }
                    return isRemoved;
                } finally {
                    lock.release();
                }
            }
        } catch (IOException error) {
            throw new IllegalStateException("Hub install ledger cannot be written: " + path(), error);
        }
    }

    /**
     * Writes the whole ledger to a temporary file and moves it over the ledger file.
     *
     * @param records the records to write, sorted by source and asset id
     * @throws IOException when the ledger file cannot be replaced
     */
    private void write(List<Record> records) throws IOException {
        List<Map<String, Object>> packages = new ArrayList<>();
        records.stream().sorted((first, second) -> (first.sourceId() + "\0" + first.assetId())
                .compareTo(second.sourceId() + "\0" + second.assetId())).forEach(record -> {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("asset_id", record.assetId());
                    entry.put("kind", record.kind());
                    entry.put("version", record.version());
                    entry.put("checksum_sha256", record.checksumSha256());
                    entry.put("installed_at", record.installedAt());
                    entry.put("package_id", record.packageId());
                    entry.put("source_id", record.sourceId());
                    entry.put("update_time", record.updateTime());
                    packages.add(entry);
                });
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("packages", packages);
        Path file = path();
        Path temporary = Files.createTempFile(kindRoot, "." + file.getFileName() + ".", ".tmp");
        try {
            Files.writeString(temporary, JSON.writeValueAsString(payload) + "\n", StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Record record(Map<?, ?> values) {
        String assetId = text(values.get("asset_id"));
        String kind = text(values.get("kind"));
        String version = text(values.get("version"));
        String checksum = text(values.get("checksum_sha256"));
        String installedAt = text(values.get("installed_at"));
        if (assetId.isEmpty() || kind.isEmpty() || version.isEmpty() || checksum.isEmpty()
                || installedAt.isEmpty()) {
            return null;
        }
        String packageId = text(values.get("package_id"));
        String sourceId = text(values.get("source_id"));
        Object rawUpdateTime = values.get("update_time");
        long updateTime = rawUpdateTime instanceof Number number && number.longValue() > 0
                ? number.longValue() : 0;
        return new Record(assetId, kind, version, checksum, installedAt,
                packageId.isEmpty() ? assetId : packageId, sourceId.isEmpty() ? DEFAULT_SOURCE_ID : sourceId,
                updateTime);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
