/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The file operations of one tenant profile for the workspace interface: list a directory, delete entries,
 * preview a file, download a file or directory, and measure the space the profile uses (port of the Python
 * {@code service.py}).
 *
 * <p>Every path a request names is relative to the tenant profile directory, the one that holds
 * {@code agent/}. A path that leaves that directory is refused, also when it leaves it through a symbolic
 * link. Deletion is limited to the deletable zones (see {@link WorkspaceZones}) and never follows a symbolic
 * link: the link is removed, its target stays.
 *
 * @since 2026-12-23
 */
public final class WorkspaceService {
    /** Deepest directory level a deletion may reach, counted from the directory that is deleted. */
    public static final int DEFAULT_MAX_DELETE_DEPTH = 32;

    /** Most entries a deletion may remove. */
    public static final int DEFAULT_MAX_DELETE_ENTRIES = 5000;

    /** Bytes a preview returns unless the request asks for another limit. */
    public static final int DEFAULT_PREVIEW_MAX_BYTES = 512 * 1024;

    /** Most bytes a preview returns, whatever the request asks for. */
    public static final int PREVIEW_HARD_MAX_BYTES = 1024 * 1024;

    /** Most bytes a download carries. */
    public static final long DEFAULT_MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;
    private static final Map<String, String> MIME_TYPES = Map.ofEntries(
            Map.entry("md", "text/markdown"), Map.entry("txt", "text/plain"),
            Map.entry("json", "application/json"), Map.entry("csv", "text/csv"),
            Map.entry("yaml", "application/yaml"), Map.entry("yml", "application/yaml"),
            Map.entry("html", "text/html"), Map.entry("htm", "text/html"),
            Map.entry("pdf", "application/pdf"), Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("gif", "image/gif"),
            Map.entry("svg", "image/svg+xml"), Map.entry("webp", "image/webp"), Map.entry("zip", "application/zip"));

    /** A business failure of the workspace interface. The code is the one the gateway and the console expect. */
    public static final class WorkspaceException extends RuntimeException {
        private final String code;
        private final Map<String, Object> details;

        /**
         * Creates the failure.
         *
         * @param code the error code, such as {@code BAD_REQUEST}, {@code NOT_FOUND} or {@code FORBIDDEN}
         * @param message the message, also used as the {@code error} of a failed deletion
         */
        public WorkspaceException(String code, String message) {
            this(code, message, Map.of());
        }

        /**
         * Creates the failure with details.
         *
         * @param code the error code
         * @param message the message
         * @param details the details the response carries
         */
        public WorkspaceException(String code, String message, Map<String, Object> details) {
            super(message);
            this.code = code;
            this.details = Map.copyOf(details);
        }

        /**
         * Returns the error code.
         *
         * @return the error code
         */
        public String code() {
            return code;
        }

        /**
         * Returns the details of the failure.
         *
         * @return the details of the failure
         */
        public Map<String, Object> details() {
            return details;
        }
    }

    private final Path tenantRoot;
    private final WorkspaceZones zones;
    private final int maxDeleteDepth;
    private final int maxDeleteEntries;
    private final long maxDownloadBytes;

    /**
     * Creates the service of one tenant profile.
     *
     * @param tenantRoot the tenant profile directory, the one that holds {@code agent/}
     */
    public WorkspaceService(Path tenantRoot) {
        this(tenantRoot, new WorkspaceZones(), DEFAULT_MAX_DELETE_DEPTH, DEFAULT_MAX_DELETE_ENTRIES,
                DEFAULT_MAX_DOWNLOAD_BYTES);
    }

    /**
     * Creates the service with explicit limits, for tests.
     *
     * @param tenantRoot the tenant profile directory
     * @param zones the zone rules
     * @param maxDeleteDepth deepest directory level a deletion may reach
     * @param maxDeleteEntries most entries a deletion may remove
     * @param maxDownloadBytes most bytes a download carries
     */
    public WorkspaceService(Path tenantRoot, WorkspaceZones zones, int maxDeleteDepth, int maxDeleteEntries,
            long maxDownloadBytes) {
        this.tenantRoot = tenantRoot.toAbsolutePath().normalize();
        this.zones = zones;
        this.maxDeleteDepth = Math.max(1, maxDeleteDepth);
        this.maxDeleteEntries = Math.max(1, maxDeleteEntries);
        this.maxDownloadBytes = Math.max(1, maxDownloadBytes);
    }

    /** A prepared download: the bytes, the file name and the content type. */
    public record Download(String filename, String contentType, byte[] content) {
    }

    /**
     * Resolves a path of a request to its location, refusing every path that leaves the profile directory.
     *
     * @param relativePath the path relative to the profile directory, may be {@code null} for the directory
     *                     itself
     * @return the location; a symbolic link on the way is resolved, so the check sees where it leads
     * @throws WorkspaceException {@code BAD_REQUEST} for an invalid path, {@code FORBIDDEN} for one that
     *                             leaves the profile directory
     */
    public Path resolve(String relativePath) {
        String relative = normalize(relativePath);
        Path root = realPath(tenantRoot);
        if (relative.isEmpty()) {
            return root;
        }
        Path candidate = tenantRoot.resolve(relative).toAbsolutePath().normalize();
        if (!candidate.startsWith(tenantRoot)) {
            throw new WorkspaceException("FORBIDDEN", "path escapes tenant root");
        }
        Path resolved = realPath(candidate);
        if (!resolved.startsWith(root)) {
            throw new WorkspaceException("FORBIDDEN", "path escapes tenant root");
        }
        return resolved;
    }

    /**
     * The location with every existing symbolic link resolved; parts that do not exist yet are kept as
     * written. A directory that was never created therefore still resolves to its lexical location under the
     * profile, the way the Python {@code Path.resolve()} does.
     *
     * @param path the path to resolve
     * @return the path with every existing part resolved to its real location
     */
    private static Path realPath(Path path) {
        Path existing = path;
        java.util.ArrayDeque<String> missing = new java.util.ArrayDeque<>();
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            Path name = existing.getFileName();
            missing.push(name == null ? "" : name.toString());
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new WorkspaceException("FORBIDDEN", "path escapes tenant root");
        }
        try {
            Path resolved = existing.toRealPath();
            for (String part : missing) {
                if (!part.isEmpty()) {
                    resolved = resolved.resolve(part);
                }
            }
            return resolved.normalize();
        } catch (IOException error) {
            throw new WorkspaceException("FORBIDDEN", "path escapes tenant root");
        }
    }

    /**
     * Lists the entries of a directory.
     *
     * @param relativePath the directory relative to the profile directory, {@code null} for the profile
     *                     directory itself
     * @return {@code relative_path} and {@code entries}, each with its name, path, type, size, times, zone and
     *         whether it can be deleted
     * @throws WorkspaceException {@code BAD_REQUEST} when the path is invalid or not a directory
     */
    public Map<String, Object> listTree(String relativePath) {
        String relative = normalize(relativePath);
        Path target = resolve(relative);
        // A directory that was never created lists as empty, so the console can still offer its paths.
        if (!Files.isDirectory(target)) {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new WorkspaceException("BAD_REQUEST", "relative_path is not a directory");
            }
            return treeResult(relative, List.of());
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        List<Path> children = new ArrayList<>();
        try (Stream<Path> stream = Files.list(target)) {
            children.addAll(stream.toList());
        } catch (IOException error) {
            throw new WorkspaceException("INTERNAL_ERROR", error.getMessage());
        }
        children.sort(Comparator.comparing((Path path) -> !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .thenComparing(path -> path.getFileName().toString().toLowerCase(Locale.ROOT)));
        for (Path child : children) {
            try {
                entries.add(entry(relative, child));
            } catch (IOException error) {
                // An entry that cannot be read is left out, as in Python.
            }
        }
        return treeResult(relative, entries);
    }

    /**
     * Deletes entries, one result per path.
     *
     * @param relativePaths the paths relative to the profile directory
     * @return {@code results}, one per path: the normalized path, whether it was deleted, the {@code error}
     *         when it was not, and the {@code freed_bytes}
     */
    public Map<String, Object> deleteEntries(List<?> relativePaths) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (Object raw : relativePaths == null ? List.of() : relativePaths) {
            results.add(deleteOne(String.valueOf(raw)));
        }
        return Map.of("results", results);
    }

    /**
     * Previews a text file: its first bytes, cut at the limit. A binary file answers {@code content=null}.
     *
     * @param relativePath the file relative to the profile directory
     * @param maxBytes the most bytes to return, {@code null} for {@link #DEFAULT_PREVIEW_MAX_BYTES}
     * @return {@code relative_path}, {@code truncated} and {@code content}
     * @throws WorkspaceException {@code BAD_REQUEST} for an invalid path or a directory, {@code NOT_FOUND}
     *                             when the file is not there
     */
    public Map<String, Object> previewFile(String relativePath, Long maxBytes) {
        String relative = normalize(relativePath);
        if (relative.isEmpty()) {
            throw new WorkspaceException("BAD_REQUEST", "relative_path required");
        }
        Path target = resolve(relative);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new WorkspaceException("NOT_FOUND", "path not found");
        }
        if (Files.isDirectory(target)) {
            throw new WorkspaceException("BAD_REQUEST", "path is a directory");
        }
        if (!Files.isRegularFile(target)) {
            throw new WorkspaceException("BAD_REQUEST", "path is not a file");
        }
        long limit = maxBytes == null || maxBytes <= 0 ? DEFAULT_PREVIEW_MAX_BYTES : maxBytes;
        limit = Math.min(limit, PREVIEW_HARD_MAX_BYTES);
        byte[] sample;
        try (var input = Files.newInputStream(target, StandardOpenOption.READ)) {
            // Only the first limit + 1 bytes are read, so a large file never loads as a whole.
            sample = input.readNBytes((int) limit + 1);
        } catch (IOException error) {
            throw new WorkspaceException("INTERNAL_ERROR", error.getMessage());
        }
        boolean isTruncated = sample.length > limit;
        byte[] content = isTruncated ? java.util.Arrays.copyOf(sample, (int) limit) : sample;
        if (looksBinary(content)) {
            return previewResult(relative, isTruncated, null);
        }
        return previewResult(relative, isTruncated, new String(content, StandardCharsets.UTF_8));
    }

    /**
     * Prepares a download: a file as it is, a directory as a zip archive that leaves symbolic links out.
     *
     * @param relativePath the path relative to the profile directory
     * @return the download
     * @throws WorkspaceException {@code BAD_REQUEST} for an invalid path or a download above the limit,
     *                             {@code NOT_FOUND} when the path is not there
     */
    public Download downloadPayload(String relativePath) {
        String relative = normalize(relativePath);
        if (relative.isEmpty()) {
            throw new WorkspaceException("BAD_REQUEST", "relative_path required");
        }
        Path target = resolve(relative);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new WorkspaceException("NOT_FOUND", "path not found");
        }
        if (Files.isRegularFile(target)) {
            long size;
            try {
                size = Files.size(target);
            } catch (IOException error) {
                throw new WorkspaceException("INTERNAL_ERROR", error.getMessage());
            }
            if (size > maxDownloadBytes) {
                throw new WorkspaceException("BAD_REQUEST", "download_too_large");
            }
            try {
                String name = target.getFileName().toString();
                return new Download(name, mimeHint(name), Files.readAllBytes(target));
            } catch (IOException error) {
                throw new WorkspaceException("INTERNAL_ERROR", error.getMessage());
            }
        }
        if (!Files.isDirectory(target)) {
            throw new WorkspaceException("BAD_REQUEST", "path is not a file or directory");
        }
        try {
            List<Path> files = new ArrayList<>();
            long total = 0;
            try (Stream<Path> stream = Files.walk(target)) {
                for (Path path : (Iterable<Path>) stream::iterator) {
                    // A symbolic link is left out: following it could pack a file from outside the profile.
                    if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                        continue;
                    }
                    total += Files.size(path);
                    if (total > maxDownloadBytes) {
                        throw new WorkspaceException("BAD_REQUEST", "download_too_large");
                    }
                    files.add(path);
                }
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
                for (Path file : files) {
                    zip.putNextEntry(new ZipEntry(target.relativize(file).toString().replace('\\', '/')));
                    Files.copy(file, zip);
                    zip.closeEntry();
                }
            }
            byte[] content = buffer.toByteArray();
            if (content.length > maxDownloadBytes) {
                throw new WorkspaceException("BAD_REQUEST", "download_too_large");
            }
            return new Download(target.getFileName() + ".zip", "application/zip", content);
        } catch (WorkspaceException error) {
            throw error;
        } catch (IOException error) {
            throw new WorkspaceException("INTERNAL_ERROR", error.getMessage());
        }
    }

    /**
     * Measures the space the profile uses: the size of every regular file, links excluded.
     *
     * @return the bytes used, {@code 0} when the profile directory does not exist
     */
    public long measureUsedBytes() {
        if (!Files.isDirectory(tenantRoot)) {
            return 0;
        }
        long total = 0;
        try (Stream<Path> stream = Files.walk(tenantRoot)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (Files.isSymbolicLink(path) || !Files.isRegularFile(path)) {
                    continue;
                }
                try {
                    total += Files.readAttributes(path, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS).size();
                } catch (IOException ignored) {
                    // A file that vanished or cannot be read contributes nothing.
                }
            }
        } catch (IOException | UncheckedIOException error) {
            // A directory that cannot be walked is skipped; the next measurement includes it again.
        }
        return total;
    }

    /**
     * The profile directory with its own links resolved; the base of every containment check.
     *
     * @return the real location of the profile directory
     */
    private Path profileRoot() {
        try {
            return Files.exists(tenantRoot) ? tenantRoot.toRealPath() : tenantRoot;
        } catch (IOException error) {
            return tenantRoot;
        }
    }

    private static String normalize(String relativePath) {
        try {
            return WorkspaceZones.normalizeRelativePath(relativePath);
        } catch (IllegalArgumentException error) {
            throw new WorkspaceException("BAD_REQUEST", "invalid relative_path");
        }
    }

    private Map<String, Object> entry(String parent, Path child) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(child, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        boolean isDirectory = attributes.isDirectory();
        String name = child.getFileName().toString();
        String relativePath = parent.isEmpty() ? name : parent + "/" + name;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);
        entry.put("relative_path", relativePath);
        entry.put("is_dir", isDirectory);
        // The size of a directory is not measured while listing; the console asks for it separately.
        entry.put("size_bytes", isDirectory ? null : attributes.size());
        entry.put("mtime_ms", attributes.lastModifiedTime().toMillis());
        entry.put("ctime_ms", attributes.creationTime().toMillis());
        entry.put("zone", zones.classify(relativePath).wireName());
        entry.put("deletable", zones.isDeletable(relativePath));
        entry.put("mime_hint", isDirectory ? null : mimeHint(name));
        return entry;
    }

    private static Map<String, Object> treeResult(String relativePath, List<Map<String, Object>> entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("relative_path", relativePath);
        result.put("entries", entries);
        return result;
    }

    private static Map<String, Object> previewResult(String relativePath, boolean isTruncated, String content) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("relative_path", relativePath);
        result.put("truncated", isTruncated);
        result.put("content", content);
        return result;
    }

    private Map<String, Object> deleteOne(String relativePath) {
        String relative;
        try {
            relative = WorkspaceZones.normalizeRelativePath(relativePath);
        } catch (IllegalArgumentException error) {
            return deleteResult(relativePath, "bad_path");
        }
        if (relative.isEmpty() || !zones.isDeletable(relative)) {
            return deleteResult(relative, "forbidden_zone");
        }
        Path lexical = tenantRoot;
        for (String part : relative.split("/")) {
            lexical = lexical.resolve(part);
        }
        Path root = profileRoot();
        boolean isLink = Files.isSymbolicLink(lexical);
        if (!isLink && !Files.exists(lexical, LinkOption.NOFOLLOW_LINKS)) {
            return deleteResult(relative, "not_found");
        }
        try {
            if (isLink) {
                // Only the link goes; its target may lie outside the profile and must stay.
                Files.delete(lexical);
                return deleteResult(relative, null, 0);
            }
            // The real location is checked again, against links in the way of the lexical path.
            Path resolved = lexical.toRealPath();
            String resolvedRelative;
            try {
                resolvedRelative = root.relativize(resolved).toString().replace('\\', '/');
            } catch (IllegalArgumentException error) {
                return deleteResult(relative, "bad_path");
            }
            if (resolvedRelative.startsWith("../") || !zones.isDeletable(resolvedRelative)) {
                return deleteResult(relative, "forbidden_zone");
            }
            long freed;
            if (Files.isDirectory(resolved)) {
                freed = assertDeleteBudget(resolved);
                removeTree(resolved);
            } else {
                freed = Math.max(0, Files.size(resolved));
                Files.delete(resolved);
            }
            return deleteResult(relative, null, freed);
        } catch (WorkspaceException error) {
            return deleteResult(relative, error.getMessage());
        } catch (java.nio.file.NoSuchFileException error) {
            return deleteResult(relative, "not_found");
        } catch (IOException error) {
            return deleteResult(relative, "io_error");
        }
    }

    /**
     * Checks that the deletion stays within its limits and returns the bytes it frees.
     *
     * @param isDirectory the directory the deletion starts at
     * @return the bytes the deletion frees
     * @throws IOException when the directory cannot be walked
     * @throws WorkspaceException {@code BAD_REQUEST} with {@code delete_too_deep} or {@code delete_too_many} when a
     *         limit is exceeded
     */
    private long assertDeleteBudget(Path directory) throws IOException {
        long freed = 0;
        long count = 0;
        // The walk reaches one level past the depth limit, which is enough to see a directory too deep.
        try (Stream<Path> stream = Files.walk(directory, maxDeleteDepth + 1)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (path.equals(directory)) {
                    continue;
                }
                long depth = directory.relativize(path).getNameCount();
                if (depth >= maxDeleteDepth && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isSymbolicLink(path)) {
                    throw new WorkspaceException("BAD_REQUEST", "delete_too_deep");
                }
                count++;
                if (count > maxDeleteEntries) {
                    throw new WorkspaceException("BAD_REQUEST", "delete_too_many");
                }
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    freed += Files.readAttributes(path, BasicFileAttributes.class,
                            LinkOption.NOFOLLOW_LINKS).size();
                }
            }
        }
        return freed;
    }

    /**
     * Removes a directory tree from the leaves up, without following a symbolic link.
     *
     * @param isDirectory the directory to remove
     * @throws IOException when a file or directory cannot be removed
     */
    private static void removeTree(Path directory) throws IOException {
        List<Path> paths = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(directory)) {
            paths.addAll(stream.toList());
        }
        paths.sort(Comparator.reverseOrder());
        for (Path path : paths) {
            Files.deleteIfExists(path);
        }
    }

    private static Map<String, Object> deleteResult(String relativePath, String error) {
        return deleteResult(relativePath, error, 0);
    }

    private static Map<String, Object> deleteResult(String relativePath, String error, long freedBytes) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("relative_path", relativePath);
        result.put("ok", error == null);
        result.put("error", error);
        if (error == null) {
            result.put("freed_bytes", freedBytes);
        }
        return result;
    }

    /**
     * Python's rule: a NUL byte, or many unprintable control characters, make a binary file.
     *
     * @param sample the leading bytes of the file
     * @return whether the file is taken to be binary
     */
    private static boolean looksBinary(byte[] sample) {
        if (sample.length == 0) {
            return false;
        }
        int textish = 0;
        for (byte value : sample) {
            int unsigned = value & 0xFF;
            if (unsigned == 0) {
                return true;
            }
            if (unsigned == 9 || unsigned == 10 || unsigned == 13 || unsigned >= 32) {
                textish++;
            }
        }
        return textish / (double) sample.length < 0.85D;
    }

    private static String mimeHint(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return null;
        }
        String extension = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return MIME_TYPES.getOrDefault(extension, URLConnection.guessContentTypeFromName(name));
    }
}
