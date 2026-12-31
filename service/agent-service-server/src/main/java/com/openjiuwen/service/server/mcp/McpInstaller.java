/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.server.skill.FileTrees;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Puts packages into the directories of one user and takes them out again.
 *
 * <p>A package is prepared in a hidden directory next to its place and moved there under the lock of the MCP directory,
 * together with its entry in the ledger. Whatever fails before leaves nothing behind.
 *
 * @since 2026-12-28
 */
final class McpInstaller {
    private static final Logger log = LoggerFactory.getLogger(McpInstaller.class);
    private static final String MANIFEST = "manifest.json";
    private static final String HIDDEN = ".staging-";

    private final Path mcpDirectory;
    private final McpPackages packages;
    private final McpInstallLedger ledger;
    private final McpStateStore state;
    private final Clock clock;

    /**
     * Creates the installer of one user.
     *
     * @param mcpDirectory MCP directory of the user
     * @param clock current time
     */
    McpInstaller(Path mcpDirectory, Clock clock) {
        this.mcpDirectory = mcpDirectory.toAbsolutePath().normalize();
        this.packages = new McpPackages(this.mcpDirectory);
        this.ledger = new McpInstallLedger(this.mcpDirectory);
        this.state = new McpStateStore(this.mcpDirectory);
        this.clock = clock;
    }

    /**
     * A package of a hub to install.
     *
     * @param assetId asset id
     * @param sourceId source
     * @param name package name the hub gives
     * @param version version
     * @param checksum SHA-256, may be empty
     * @param updateTime content time in Unix milliseconds, 0 when unknown
     */
    record Origin(String assetId, String sourceId, String name, String version, String checksum, long updateTime) {
    }

    /** Writes the content of a package into an empty directory. */
    @FunctionalInterface
    interface Content {
        /**
         * Writes the content.
         *
         * @param directory the empty directory
         * @throws IOException when it cannot be written
         */
        void writeTo(Path directory) throws IOException;
    }

    /**
     * Checks that a package can be installed, before it is downloaded.
     *
     * @param origin what is to be installed
     * @throws McpRequestException when the name is not usable or taken
     */
    void requireAvailable(Origin origin) {
        requireFree(requireHubName(origin.name()), origin);
    }

    /**
     * Installs a package of a hub.
     *
     * @param origin what is installed
     * @param content its content
     * @return the package id
     * @throws McpRequestException when the name is taken or the package is refused; nothing has changed then
     * @throws McpStorageException when files cannot be written; nothing has changed then
     */
    String install(Origin origin, Content content) {
        return prepared(McpPackage.ORIGIN_HUB, staging -> {
            Path unpacked = Files.createDirectory(staging.resolve("content"));
            content.writeTo(unpacked);
            Path root = packageRoot(unpacked);
            requireNoLinks(root, "Hub package must not contain symbolic links");
            String id = requireHubName(origin.name());
            Path staged = Files.move(root, Files.createDirectory(staging.resolve("package")).resolve(id));
            read(staged, McpPackage.ORIGIN_HUB);
            commit(staged, origin);
            return id;
        });
    }

    /**
     * Moves the prepared package to its place and records it.
     *
     * @param staged the prepared package; its directory has the package id as name
     * @param origin the package of the hub it was made from
     * @throws IOException when the package cannot be moved
     */
    private void commit(Path staged, Origin origin) throws IOException {
        String id = staged.getFileName().toString();
        Path target = packages.directoryOf(McpPackage.ORIGIN_HUB).resolve(id);
        ReentrantLock lock = McpFiles.lockOf(mcpDirectory);
        lock.lock();
        try {
            if (isInstalled(id, origin)) {
                // Another request installed the same package meanwhile.
                return;
            }
            requireFree(id, origin);
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
            boolean isRecorded = false;
            try {
                ledger.put(new McpInstallLedger.Entry(origin.assetId(), id, origin.sourceId(), origin.version(),
                        origin.checksum(), clock.instant().toString(), origin.updateTime()));
                isRecorded = true;
            } finally {
                if (!isRecorded) {
                    // Back into the hidden directory, which is deleted in every case.
                    Files.move(target, staged, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private boolean isInstalled(String id, Origin origin) {
        return Files.isDirectory(packages.directoryOf(McpPackage.ORIGIN_HUB).resolve(id))
                && ledger.entries().stream().anyMatch(entry -> entry.packageId().equals(id)
                        && entry.assetId().equals(origin.assetId()) && entry.sourceId().equals(origin.sourceId()));
    }

    /**
     * Imports a package from a directory or a zip file of this machine.
     *
     * @param given absolute path
     * @param unpack unpacks an archive (first argument) into an empty directory (second argument)
     * @return the package id
     * @throws McpRequestException when the path or the package is refused; nothing has changed then
     * @throws McpStorageException when files cannot be written; nothing has changed then
     */
    String importFrom(String given, Unpacking unpack) {
        Path path = importPath(given);
        return prepared(McpPackage.ORIGIN_LOCAL, staging -> {
            Path source = path;
            if (!Files.isDirectory(path)) {
                String name = path.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    throw McpRequestException.badRequest("unsupported archive format");
                }
                // An archive without a directory inside has only its own name to become the package id.
                source = staging.resolve(requireName(name.substring(0, name.length() - ".zip".length())));
                Files.createDirectory(source);
                unpack.unpack(path, source);
            }
            Path root = importRoot(source);
            String id = requireName(root.getFileName().toString());
            requireNoLinks(root, "symbolic links are not allowed in package: " + id);
            Path staged = Files.createDirectory(staging.resolve(".package")).resolve(id);
            FileTrees.copy(root, staged);
            commitImport(staged, read(staged, McpPackage.ORIGIN_LOCAL));
            return id;
        });
    }

    /** Unpacks an archive. */
    @FunctionalInterface
    interface Unpacking {
        /**
         * Unpacks an archive.
         *
         * @param archive the archive
         * @param directory empty directory
         * @throws IOException when it cannot be written
         */
        void unpack(Path archive, Path directory) throws IOException;
    }

    private void commitImport(Path staged, McpPackage item) throws IOException {
        String id = item.id();
        Path target = packages.directoryOf(McpPackage.ORIGIN_LOCAL).resolve(id);
        ReentrantLock lock = McpFiles.lockOf(mcpDirectory);
        lock.lock();
        try {
            boolean isMoved = false;
            boolean isRecorded = false;
            try {
                if (state.isPackaged(id) || state.<Boolean>update(servers -> servers.containsKey(id))) {
                    throw McpRequestException.badRequest("MCP package '" + id + "' already exists");
                }
                Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE);
                isMoved = true;
                state.update(servers -> {
                    Map<String, Object> server = new LinkedHashMap<>();
                    server.put("enabled", false);
                    server.put(McpStateStore.STATE, McpStateStore.REGISTERED);
                    server.put("integration_type", item.integrationType());
                    server.put("update_time", clock.millis());
                    return servers.put(id, server);
                });
                isRecorded = true;
            } finally {
                if (isMoved && !isRecorded) {
                    Files.move(target, staged, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Removes the files and the records of a package.
     *
     * @param item the package
     * @throws McpRequestException when it comes with the product
     * @throws McpStorageException when it cannot be removed; it is then still installed
     */
    void remove(McpPackage item) {
        if (McpPackage.ORIGIN_BUILTIN.equals(item.origin())) {
            throw new McpRequestException("bad_request", "MCP_BUILTIN_NOT_REMOVABLE",
                    "builtin connector cannot be removed", item.id());
        }
        prepared(item.origin(), staging -> {
            Path target = packages.directoryOf(item.origin()).resolve(item.id());
            Path trash = staging.resolve(item.id());
            ReentrantLock lock = McpFiles.lockOf(mcpDirectory);
            lock.lock();
            try {
                if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(target, trash, StandardCopyOption.ATOMIC_MOVE);
                }
                boolean isForgotten = false;
                try {
                    // The ledger comes last: nothing can fail after it, so it never has to be undone. A lost
                    // state only means "not connected", which is true here.
                    state.update(servers -> servers.remove(item.id()));
                    if (McpPackage.ORIGIN_HUB.equals(item.origin())) {
                        ledger.remove(item.id());
                    }
                    isForgotten = true;
                } finally {
                    if (!isForgotten && Files.isDirectory(trash)) {
                        Files.move(trash, target, StandardCopyOption.ATOMIC_MOVE);
                    }
                }
            } finally {
                lock.unlock();
            }
            return item.id();
        });
    }

    /**
     * Refuses a name that belongs to something else.
     *
     * @param id package id
     * @param origin the package that wants the name
     */
    private void requireFree(String id, Origin origin) {
        if (state.isBuiltin(id)) {
            throw McpRequestException.badRequest("Hub MCP package conflicts with built-in: " + id);
        }
        boolean isPresent = Files.exists(packages.directoryOf(McpPackage.ORIGIN_HUB).resolve(id),
                LinkOption.NOFOLLOW_LINKS);
        Optional<McpInstallLedger.Entry> owner = ledger.entries().stream()
                .filter(entry -> entry.packageId().equals(id)).findFirst();
        if (isPresent && owner.isPresent()) {
            if (!owner.get().sourceId().equals(origin.sourceId())) {
                throw McpRequestException.badRequest("Hub mcp package id '" + id
                        + "' is already installed from source " + owner.get().sourceId());
            }
            if (!owner.get().assetId().equals(origin.assetId())) {
                throw McpRequestException.badRequest("Hub mcp package id '" + id
                        + "' is owned by another Hub asset");
            }
        }
        if (isPresent) {
            throw McpRequestException.badRequest("Hub mcp destination already exists: " + id);
        }
        if (state.isPackaged(id) || owner.isEmpty() && state.customServers().containsKey(id)) {
            // The Python kernel does not check this: the package would hide the user's server and take its record.
            throw new McpRequestException("bad_request", "MCP_NAME_CONFLICT", "MCP name '" + id
                    + "' conflicts with an installed connector; remove it first", id);
        }
    }

    /**
     * Runs a step with a hidden directory that is deleted afterwards.
     *
     * @param origin origin of the package, which decides the directory
     * @param step the work; it receives the hidden directory
     * @return the package id the step returns
     */
    private String prepared(String origin, Step step) {
        Path staging = null;
        try {
            Path root = packages.directoryOf(origin);
            if (!Files.isDirectory(root)) {
                Files.createDirectories(root);
            }
            staging = Files.createTempDirectory(root, HIDDEN);
            return step.run(staging);
        } catch (IOException | UncheckedIOException e) {
            throw new McpStorageException("The connector package cannot be written or removed", e);
        } finally {
            if (staging != null) {
                delete(staging);
            }
        }
    }

    /** One step of an installation. */
    private interface Step {
        /**
         * Runs the step.
         *
         * @param staging hidden directory for its files, deleted afterwards
         * @return the package id
         * @throws IOException when files cannot be read, written or moved
         */
        String run(Path staging) throws IOException;
    }

    private static McpPackage read(Path directory, String origin) {
        try {
            return McpPackages.read(directory, origin);
        } catch (McpPackages.InvalidPackageException e) {
            throw McpRequestException.badRequest(e.getMessage());
        }
    }

    /**
     * Finds the manifest nearest to the top: bundled skills can have manifests of their own further down.
     *
     * @param unpacked directory with the content of the archive
     * @return the directory of that manifest
     * @throws IOException when the directory cannot be read
     */
    private static Path packageRoot(Path unpacked) throws IOException {
        try (Stream<Path> files = Files.walk(unpacked)) {
            List<Path> roots = files.filter(file -> file.endsWith(MANIFEST)
                    && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)).map(Path::getParent).toList();
            int depth = roots.stream().mapToInt(Path::getNameCount).min().orElse(0);
            List<Path> nearest = roots.stream().filter(root -> root.getNameCount() == depth).toList();
            if (nearest.size() != 1) {
                throw McpRequestException.badRequest("Hub mcp ZIP must contain exactly one manifest.json");
            }
            return nearest.get(0);
        }
    }

    private static Path importPath(String given) {
        if (given.contains("://")) {
            throw McpRequestException.badRequest("仅支持本地文件路径，不支持 URL 协议");
        }
        Path path;
        try {
            path = Path.of("~".equals(given) || given.startsWith("~/")
                    ? System.getProperty("user.home") + given.substring(1) : given);
        } catch (InvalidPathException e) {
            throw McpRequestException.badRequest("path 包含非法字符");
        }
        if (!path.isAbsolute()) {
            throw McpRequestException.badRequest("path 仅支持绝对路径");
        }
        path = path.normalize();
        if (path.getFileName() == null || !Files.exists(path)) {
            throw McpRequestException.badRequest("路径不存在: " + given);
        }
        if (Files.isSymbolicLink(path)) {
            throw McpRequestException.badRequest("path 不支持符号链接: " + given);
        }
        return path;
    }

    private static Path importRoot(Path source) throws IOException {
        if (Files.isRegularFile(source.resolve(MANIFEST))) {
            return source;
        }
        try (Stream<Path> children = Files.list(source)) {
            List<Path> roots = children.filter(child -> Files.isRegularFile(child.resolve(MANIFEST))).toList();
            if (roots.size() != 1) {
                throw McpRequestException.badRequest("mcp package missing/corrupt manifest.json");
            }
            return roots.get(0);
        }
    }

    private static void requireNoLinks(Path root, String message) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            if (files.anyMatch(file -> Files.isSymbolicLink(file)
                    || !Files.isDirectory(file) && !Files.isRegularFile(file))) {
                throw McpRequestException.badRequest(message);
            }
        }
    }

    private static String requireHubName(String name) {
        if (name.startsWith(".") || !McpNames.isPathSafe(name)) {
            throw McpRequestException.badRequest("Hub MCP package name is invalid");
        }
        return name;
    }

    private static String requireName(String name) {
        if (name.startsWith(".") || !McpNames.isPathSafe(name)) {
            throw McpRequestException.badRequest("invalid mcp name: the package directory needs a plain name");
        }
        return name;
    }

    private static void delete(Path directory) {
        try {
            FileTrees.delete(directory);
        } catch (IOException e) {
            // Hidden directories are never read as packages.
            log.warn("Temporary files of a connector package cannot be deleted, failure={}",
                    e.getClass().getSimpleName());
        }
    }
}
