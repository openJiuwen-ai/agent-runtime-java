/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.ExpertPackages;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Installs and uninstalls Agent template packages from the Hub (port of the Python
 * {@code install_equipment_from_hub_gated} and {@code uninstall_equipment} for the {@code agent_templates}
 * kind).
 *
 * <p>Install checks the hidden Hub list and the expert package grants first, resolves the asset version and
 * its artifact on the Hub, downloads and extracts the archive under the bounds of
 * {@link HubPackageDownloader}, validates the manifest ({@code package_type} is {@code agent_template} and
 * {@code name} is the package id), moves it into {@code local/<package_id>} and records it in
 * {@link HubInstallState}. Uninstall removes the package directory and its ledger record.
 *
 * @since 2026-12-23
 */
public final class AgentTemplateHubInstaller {

    /** The result of an install or uninstall call. */
    public record Result(boolean isOk, String packageId, String version, String error) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KIND = "agent_template";

    private final Path kindRoot;
    private final Path localRoot;
    private final HubClient client;
    private final HubPackageDownloader downloader;
    private final HubInstallState state;
    private final List<ExpertPackages.Package> granted;

    /**
     * Creates the installer for one tenant profile.
     *
     * @param kindRoot the root of the {@code agent_templates} package kind
     * @param granted the expert packages the request is granted
     * @param client the Hub client
     * @param downloader the archive downloader
     */
    public AgentTemplateHubInstaller(Path kindRoot, List<ExpertPackages.Package> granted, HubClient client,
            HubPackageDownloader downloader) {
        this.kindRoot = kindRoot.toAbsolutePath().normalize();
        this.localRoot = this.kindRoot.resolve("local");
        this.client = client;
        this.downloader = downloader;
        this.state = new HubInstallState(this.kindRoot);
        this.granted = List.copyOf(granted);
    }

    /**
     * Installs one Agent template package from the Hub.
     *
     * @param packageId the asset id or installed package id
     * @param version the version, empty for the latest public version
     * @return the result
     */
    public Result install(String packageId, String version) {
        String requested = packageId == null ? "" : packageId.strip();
        if (!ExpertPackages.usableId(requested)) {
            return new Result(false, requested, "", "invalid agent_template name: " + requested);
        }
        if (ExpertPackages.hiddenFromEnterprise(requested)) {
            return new Result(false, requested, "", "package not available: " + requested);
        }
        if (!allowed(requested)) {
            return new Result(false, requested, "", "package not allowed: " + KIND + " " + requested);
        }
        Optional<HubInstallState.Record> known = state.find(requested);
        String runtimeId = known.map(HubInstallState.Record::packageId).orElse(requested);
        if (known.isPresent() && Files.isDirectory(localRoot.resolve(runtimeId))) {
            return new Result(true, runtimeId, known.get().version(), null);
        }
        Path staging = null;
        try {
            HubClient.AssetDetail detail = client.queryAsset(requested, version == null ? "" : version);
            String packageName = detail.packageName();
            if (!ExpertPackages.usableId(packageName)) {
                return new Result(false, requested, "", "invalid agent_template package name: " + packageName);
            }
            Path destination = localRoot.resolve(packageName);
            if (Files.exists(destination)) {
                return new Result(false, packageName, "", "agent_template destination already exists: "
                        + packageName);
            }
            HubClient.Download download = client.resolveDownload(detail.assetId(), detail.version());
            if (!download.packageName().isBlank() && !download.packageName().equals(packageName)) {
                return new Result(false, packageName, "", "Hub agent_template package id mismatch: expected "
                        + packageName + ", got " + download.packageName());
            }
            byte[] archive = downloader.download(download);
            Files.createDirectories(localRoot);
            staging = Files.createTempDirectory(localRoot, "." + packageName + ".staging-");
            downloader.extract(archive, staging);
            Path root = packageRoot(staging);
            validateManifest(root, packageName);
            Files.createDirectories(destination.getParent());
            try {
                Files.move(root, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException notAtomic) {
                Files.move(root, destination, StandardCopyOption.REPLACE_EXISTING);
            }
            state.put(new HubInstallState.Record(detail.assetId(), KIND, detail.version(),
                    download.checksumSha256(), Instant.now().toString(), packageName,
                    HubInstallState.DEFAULT_SOURCE_ID, 0));
            try {
                upsertMarketplace(packageName, detail.updateTime());
            } catch (IOException | RuntimeException marketplaceError) {
                deleteTree(destination);
                state.remove(detail.assetId());
                throw marketplaceError;
            }
            return new Result(true, packageName, detail.version(), null);
        } catch (IOException | RuntimeException error) {
            return new Result(false, requested, "", error.getMessage() == null ? "install failed" : error.getMessage());
        } finally {
            if (staging != null) {
                deleteTree(staging);
            }
        }
    }

    /**
     * Uninstalls one Agent template package.
     *
     * @param packageId the asset id or installed package id
     * @return the result
     */
    public Result uninstall(String packageId) {
        String requested = packageId == null ? "" : packageId.strip();
        if (!ExpertPackages.usableId(requested)) {
            return new Result(false, requested, "", "invalid agent_template name: " + requested);
        }
        Optional<HubInstallState.Record> known = state.find(requested);
        String runtimeId = known.map(HubInstallState.Record::packageId).orElse(requested);
        Path directory = localRoot.resolve(runtimeId);
        if (!Files.isDirectory(directory) && known.isEmpty()) {
            return new Result(false, requested, "", "agent_template not found: " + requested);
        }
        deleteTree(directory);
        state.remove(requested);
        try {
            removeMarketplace(runtimeId);
        } catch (IOException marketplaceError) {
            return new Result(false, runtimeId, known.map(HubInstallState.Record::version).orElse(""),
                    "marketplace entry cannot be removed: " + marketplaceError.getMessage());
        }
        return new Result(true, runtimeId, known.map(HubInstallState.Record::version).orElse(""), null);
    }

    /**
     * Records a Hub-installed package in {@code marketplace.json}: {@code installed=false, source=hub} with
     * the content update time of the asset, matching the Python {@code write_marketplace} callback.
     *
     * @param packageId the id of the installed package
     * @param updateTime the content update time of the asset
     * @throws IOException when the marketplace file cannot be read or written
     */
    private void upsertMarketplace(String packageId, long updateTime) throws IOException {
        Path file = kindRoot.resolve("marketplace.json");
        List<Map<String, Object>> entries = readMarketplace(file);
        Map<String, Object> record = null;
        for (Map<String, Object> entry : entries) {
            if (packageId.equals(text(entry.get("id")))) {
                record = new LinkedHashMap<>(entry);
                break;
            }
        }
        if (record == null) {
            record = new LinkedHashMap<>();
        }
        record.put("id", packageId);
        record.put("installed", false);
        record.put("source", "hub");
        long effectiveUpdate = updateTime > 0 ? updateTime : previousUpdateTime(record);
        record.put("update_time", effectiveUpdate);
        record.put("updated_at_ns", System.currentTimeMillis() * 1_000_000L);
        boolean isReplaced = false;
        for (int index = 0; index < entries.size(); index++) {
            if (packageId.equals(text(entries.get(index).get("id")))) {
                entries.set(index, record);
                isReplaced = true;
                break;
            }
        }
        if (!isReplaced) {
            entries.add(record);
        }
        writeMarketplace(file, entries);
    }

    private void removeMarketplace(String packageId) throws IOException {
        Path file = kindRoot.resolve("marketplace.json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        List<Map<String, Object>> entries = readMarketplace(file);
        boolean isChanged = entries.removeIf(entry -> packageId.equals(text(entry.get("id"))));
        if (isChanged) {
            writeMarketplace(file, entries);
        }
    }

    private static long previousUpdateTime(Map<String, Object> record) {
        Object previous = record.get("update_time");
        if (previous instanceof Number number && number.longValue() > 0) {
            return number.longValue();
        }
        return 0;
    }

    private static List<Map<String, Object>> readMarketplace(Path file) throws IOException {
        List<Map<String, Object>> entries = new ArrayList<>();
        if (!Files.isRegularFile(file)) {
            return entries;
        }
        Map<String, Object> data;
        try {
            data = JSON.readValue(Files.readString(file, StandardCharsets.UTF_8),
                    new TypeReference<Map<String, Object>>() { });
        } catch (IOException | RuntimeException error) {
            throw new IOException("marketplace.json is malformed", error);
        }
        if (data != null && data.get("plugins") instanceof List<?> plugins) {
            for (Object item : plugins) {
                if (item instanceof Map<?, ?> values) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    values.forEach((key, value) -> entry.put(String.valueOf(key), value));
                    entries.add(entry);
                }
            }
        }
        return entries;
    }

    private static void writeMarketplace(Path file, List<Map<String, Object>> entries) throws IOException {
        Files.createDirectories(file.getParent());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("plugins", entries.stream().map(AgentTemplateHubInstaller::slimEntry).toList());
        Path temporary = Files.createTempFile(file.getParent(), "." + file.getFileName() + ".", ".tmp");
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

    /**
     * Keeps the runtime marketplace contract: id, source, installed, updated_at_ns, update_time.
     *
     * @param entry the marketplace entry as stored
     * @return the entry reduced to the fields of the runtime contract
     */
    private static Map<String, Object> slimEntry(Map<String, Object> entry) {
        Map<String, Object> slim = new LinkedHashMap<>();
        slim.put("id", entry.get("id"));
        String source = text(entry.get("source"));
        if (!source.isEmpty()) {
            slim.put("source", source);
        }
        slim.put("installed", Boolean.TRUE.equals(entry.get("installed")));
        if (entry.get("updated_at_ns") instanceof Number updatedAt) {
            slim.put("updated_at_ns", updatedAt.longValue());
        }
        if (entry.get("update_time") instanceof Number updateTime) {
            slim.put("update_time", updateTime.longValue());
        }
        return slim;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /**
     * A local package is always allowed; a Hub package needs a grant of the request.
     *
     * @param packageId the id of the package the request names
     * @return whether the package may be installed for this request
     */
    private boolean allowed(String packageId) {
        if (Files.isDirectory(localRoot.resolve(packageId))) {
            return true;
        }
        return granted.stream().anyMatch(item -> item.kind() == ExpertPackages.Kind.AGENT_TEMPLATE
                && item.id().equals(packageId));
    }

    /**
     * Finds the package root of an extracted archive.
     *
     * @param staging the staging directory the archive was extracted to
     * @return the package root, the staging directory itself or its single top-level directory
     * @throws IOException when the staging directory cannot be read
     */
    private static Path packageRoot(Path staging) throws IOException {
        if (Files.isRegularFile(staging.resolve("manifest.json"))) {
            return staging;
        }
        try (Stream<Path> children = Files.list(staging)) {
            List<Path> entries = children.toList();
            if (entries.size() == 1 && Files.isDirectory(entries.get(0))
                    && Files.isRegularFile(entries.get(0).resolve("manifest.json"))) {
                return entries.get(0);
            }
        }
        throw new IllegalStateException("agent_template package missing manifest.json");
    }

    private static void validateManifest(Path root, String packageName) throws IOException {
        Path manifestFile = root.resolve("manifest.json");
        Map<String, Object> manifest = JSON.readValue(Files.readString(manifestFile, StandardCharsets.UTF_8),
                new TypeReference<Map<String, Object>>() { });
        if (!KIND.equals(manifest.get("package_type"))) {
            throw new IllegalStateException("agent_template package has another package_type");
        }
        Object name = manifest.get("name");
        if (!(name instanceof String text) || !text.strip().equals(packageName)) {
            throw new IllegalStateException("Hub agent_template package id mismatch: expected " + packageName
                    + ", got " + name);
        }
    }

    private static void deleteTree(Path path) {
        if (path == null || !Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder()).forEach(item -> {
                try {
                    Files.deleteIfExists(item);
                } catch (IOException ignored) {
                    // A file that stays behind is removed by the next cleanup.
                }
            });
        } catch (IOException ignored) {
            // A tree that cannot be walked leaves the package as it is.
        }
    }
}
