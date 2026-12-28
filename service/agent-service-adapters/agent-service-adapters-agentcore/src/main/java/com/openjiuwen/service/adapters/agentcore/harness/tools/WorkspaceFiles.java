/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.sysop.cwd.CwdContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Path-confined UTF-8 file operations used by model-visible workspace tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 * The active root is the tenant root bound to the current thread by agent-core; the workspace root is the
 * fallback when no tenant root is bound.
 */
final class WorkspaceFiles {
    /** Largest text file the read and write tools accept. */
    static final long MAX_TEXT_BYTES = 1024L * 1024L;

    /** Most directory entries one list call returns. */
    static final int MAX_LIST_ENTRIES = 1000;

    private final Path fallbackRoot;

    WorkspaceFiles(Path root) {
        this.fallbackRoot = root.toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.fallbackRoot);
        } catch (IOException error) {
            throw new IllegalArgumentException("cannot create workspace root", error);
        }
    }

    Map<String, Object> read(String value) {
        try {
            Path target = resolveExisting(value, false);
            long size = Files.size(target);
            if (size > MAX_TEXT_BYTES) {
                return failure("FILE_TOO_LARGE", "file exceeds the 1 MiB text limit");
            }
            return success(Map.of("path", relative(target), "content", Files.readString(target), "size", size));
        } catch (IOException | IllegalArgumentException error) {
            return failure("FILE_READ_FAILED", safeMessage(error));
        }
    }

    Map<String, Object> list(String value) {
        try {
            Path directory = resolveExisting(value, true);
            try (Stream<Path> stream = Files.list(directory)) {
                List<Map<String, Object>> entries = stream
                        .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                        .limit(MAX_LIST_ENTRIES)
                        .map(path -> {
                            Map<String, Object> entry = new LinkedHashMap<>();
                            entry.put("path", relative(path));
                            entry.put("type",
                                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ? "directory" : "file");
                            return entry;
                        }).toList();
                return success(Map.of("path", relative(directory), "entries", entries,
                        "truncated", entries.size() == MAX_LIST_ENTRIES));
            }
        } catch (IOException | IllegalArgumentException error) {
            return failure("FILE_LIST_FAILED", safeMessage(error));
        }
    }

    Map<String, Object> write(String value, String content, boolean shouldOverwrite) {
        Path temporary = null;
        try {
            Path target = resolveForWrite(value);
            byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_TEXT_BYTES) {
                return failure("FILE_TOO_LARGE", "content exceeds the 1 MiB text limit");
            }
            if (!shouldOverwrite && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                return failure("FILE_EXISTS", "target already exists; set overwrite=true to replace it");
            }
            Files.createDirectories(target.getParent());
            verifyExistingAncestors(activeRoot(), target.getParent());
            temporary = Files.createTempFile(target.getParent(), ".jiuwenswarm-", ".tmp");
            Files.write(temporary, bytes, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return success(Map.of("path", relative(target), "bytes_written", bytes.length));
        } catch (IOException | IllegalArgumentException error) {
            return failure("FILE_WRITE_FAILED", safeMessage(error));
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // The target move succeeded or the temporary file will be reclaimed by the OS.
                }
            }
        }
    }

    Map<String, Object> edit(String value, String oldText, String newText, boolean shouldReplaceAll) {
        if (value == null || value.isBlank() || oldText == null || oldText.isEmpty() || newText == null) {
            return failure("INVALID_EDIT_INPUT", "edit_file requires path, non-empty old_string and new_string");
        }
        try {
            Path target = resolveExisting(value, false);
            if (Files.size(target) > MAX_TEXT_BYTES) {
                return failure("FILE_TOO_LARGE", "file exceeds the 1 MiB text limit");
            }
            String content = Files.readString(target, StandardCharsets.UTF_8);
            int first = content.indexOf(oldText);
            if (first < 0) {
                return failure("EDIT_NOT_FOUND", "old_string was not found; read the file before retrying");
            }
            if (!shouldReplaceAll && content.indexOf(oldText, first + oldText.length()) >= 0) {
                return failure("EDIT_AMBIGUOUS",
                        "old_string matches multiple locations; supply more context or replace_all");
            }
            String updated = shouldReplaceAll ? content.replace(oldText, newText)
                    : content.substring(0, first) + newText + content.substring(first + oldText.length());
            return write(value, updated, true);
        } catch (IOException | IllegalArgumentException error) {
            return failure("FILE_EDIT_FAILED", safeMessage(error));
        }
    }

    private Path resolveExisting(String value, boolean isDirectory) throws IOException {
        Path root = activeRoot();
        Path target = resolveLexically(root, value);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("path does not exist; use list_files with path='.' to inspect "
                    + "the active workspace, then pass a workspace-relative path without the project prefix");
        }
        Path realRoot = root.toRealPath();
        Path realTarget = target.toRealPath();
        if (!realTarget.startsWith(realRoot)) {
            throw new IllegalArgumentException("path escapes the workspace");
        }
        if (isDirectory != Files.isDirectory(realTarget)) {
            throw new IllegalArgumentException(isDirectory ? "path is not a directory" : "path is not a file");
        }
        return realTarget;
    }

    private Path resolveForWrite(String value) throws IOException {
        Path root = activeRoot();
        Path target = resolveLexically(root, value);
        verifyExistingAncestors(root, target.getParent());
        if (Files.isSymbolicLink(target)) {
            throw new IllegalArgumentException("symbolic-link targets are not writable");
        }
        return target;
    }

    private Path resolveLexically(Path root, String value) {
        String candidate = value == null ? "" : value.strip();
        Path relative = candidate.isEmpty() ? Path.of(".") : Path.of(candidate);
        if (relative.isAbsolute()) {
            throw new IllegalArgumentException("absolute paths are not allowed; pass a workspace-relative path "
                    + "such as 'game.js' or 'tests/logic.test.js', or '.' to list the workspace");
        }
        Path target = root.resolve(relative).normalize();
        if (!target.startsWith(root)) {
            throw new IllegalArgumentException("path escapes the workspace");
        }
        return target;
    }

    private void verifyExistingAncestors(Path root, Path start) throws IOException {
        Path cursor = start;
        while (cursor != null && cursor.startsWith(root)) {
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                Path realRoot = root.toRealPath();
                if (!cursor.toRealPath().startsWith(realRoot)) {
                    throw new IllegalArgumentException("path escapes the workspace through a symbolic link");
                }
                return;
            }
            cursor = cursor.getParent();
        }
        throw new IllegalArgumentException("path escapes the workspace");
    }

    private String relative(Path path) {
        Path root = activeRoot();
        String value = root.relativize(path.toAbsolutePath().normalize()).toString();
        return value.isEmpty() ? "." : value.replace(path.getFileSystem().getSeparator(), "/");
    }

    private static Map<String, Object> success(Object data) {
        return Map.of("success", true, "data", data);
    }

    private static Map<String, Object> failure(String code, String message) {
        return Map.of("success", false, "error", Map.of("code", code, "message", message));
    }

    private static String safeMessage(Exception error) {
        if (error instanceof IOException) {
            return "workspace I/O failed (" + error.getClass().getSimpleName() + ")";
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? "workspace operation failed" : message;
    }

    private Path activeRoot() {
        String scopedRoot = CwdContext.getTenantRoot();
        if (scopedRoot == null || scopedRoot.isBlank()) {
            return fallbackRoot;
        }
        try {
            Path candidate = Path.of(scopedRoot).toAbsolutePath().normalize();
            if (Files.isSymbolicLink(candidate) || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("active workspace is not an existing normal directory");
            }
            return candidate.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new IllegalArgumentException("active workspace cannot be resolved", error);
        }
    }
}
