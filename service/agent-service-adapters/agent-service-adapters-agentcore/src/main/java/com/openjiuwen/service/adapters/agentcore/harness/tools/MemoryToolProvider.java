/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Workspace-confined persistent memory tools.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class MemoryToolProvider implements HarnessToolProvider {
    @Override
    public String id() {
        return "harness.memory";
    }

    @Override
    public int order() {
        return 40;
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        MemoryStore memory = new MemoryStore(context.workspaceRoot().resolve("memory"));
        Map<String, Object> path = ToolSupport.stringProperty("Memory-root-relative UTF-8 file path");
        return List.of(
                ToolSupport.function("harness.memory.search", "memory_search", "Search text in memory files.",
                        ToolSupport.schema(Map.of("query", ToolSupport.stringProperty("Literal text to find"),
                                "max_results", ToolSupport.integerProperty("Maximum matches", 1, 100)),
                                List.of("query")),
                        input -> memory.search(ToolSupport.text(input.get("query")),
                                ToolSupport.integer(input.get("max_results"), 10, 1, 100))),
                ToolSupport.function("harness.memory.get", "memory_get", "Read a line range from a memory file.",
                        ToolSupport.schema(Map.of("path", path,
                                "from_line", ToolSupport.integerProperty("Zero-based first line", 0, 1_000_000),
                                "lines", ToolSupport.integerProperty("Maximum lines", 1, 10_000)), List.of("path")),
                        input -> memory.read(ToolSupport.text(input.get("path")),
                                ToolSupport.integer(input.get("from_line"), 0, 0, 1_000_000),
                                ToolSupport.integer(input.get("lines"), 200, 1, 10_000))),
                ToolSupport.function("harness.memory.write", "write_memory", "Write or append a UTF-8 memory file.",
                        ToolSupport.schema(Map.of("path", path,
                                "content", ToolSupport.stringProperty("Memory content"),
                                "append", Map.of("type", "boolean", "description", "Append instead of replace")),
                                List.of("path", "content")),
                        input -> memory.write(ToolSupport.text(input.get("path")),
                                ToolSupport.text(input.get("content")), Boolean.TRUE.equals(input.get("append")))),
                ToolSupport.function("harness.memory.edit", "edit_memory", "Replace one exact text block in memory.",
                        ToolSupport.schema(Map.of("path", path,
                                "old_text", ToolSupport.stringProperty("Existing exact text"),
                                "new_text", ToolSupport.stringProperty("Replacement text")),
                                List.of("path", "old_text", "new_text")),
                        input -> memory.edit(ToolSupport.text(input.get("path")),
                                ToolSupport.text(input.get("old_text")), ToolSupport.text(input.get("new_text")))),
                ToolSupport.function("harness.memory.read", "read_memory", "Read a line range from a memory file.",
                        ToolSupport.schema(Map.of("path", path,
                                "offset", ToolSupport.integerProperty("Zero-based first line", 0, 1_000_000),
                                "limit", ToolSupport.integerProperty("Maximum lines", 1, 10_000)), List.of("path")),
                        input -> memory.read(ToolSupport.text(input.get("path")),
                                ToolSupport.integer(input.get("offset"), 0, 0, 1_000_000),
                                ToolSupport.integer(input.get("limit"), 200, 1, 10_000))));
    }

    private static final class MemoryStore {
        private static final long MAX_BYTES = 1024L * 1024L;
        private static final int MAX_FILES_SCANNED = 10_000;

        private final Path root;

        private MemoryStore(Path root) {
            this.root = root.toAbsolutePath().normalize();
            try {
                Files.createDirectories(this.root);
            } catch (IOException error) {
                throw new IllegalArgumentException("cannot create memory root", error);
            }
        }

        synchronized Map<String, Object> read(String value, int offset, int limit) {
            try {
                Path target = existingFile(value);
                if (Files.size(target) > MAX_BYTES) {
                    return ToolSupport.failure("MEMORY_TOO_LARGE", "memory file exceeds 1 MiB");
                }
                List<String> all = Files.readAllLines(target, StandardCharsets.UTF_8);
                int start = Math.min(offset, all.size());
                int end = Math.min(all.size(), start + limit);
                return ToolSupport.success(Map.of("path", relative(target),
                        "content", String.join(System.lineSeparator(), all.subList(start, end)),
                        "line_count", all.size(), "from_line", start, "returned_lines", end - start));
            } catch (IOException | IllegalArgumentException error) {
                return ToolSupport.failure("MEMORY_READ_FAILED", safeMessage(error));
            }
        }

        synchronized Map<String, Object> write(String value, String content, boolean shouldAppend) {
            try {
                Path target = forWrite(value);
                String previous = shouldAppend && Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                        ? Files.readString(existingFile(value), StandardCharsets.UTF_8) : "";
                String combined = previous + content;
                if (combined.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                    return ToolSupport.failure("MEMORY_TOO_LARGE", "memory file exceeds 1 MiB");
                }
                atomicWrite(target, combined);
                return ToolSupport.success(Map.of("path", relative(target), "bytes_written",
                        combined.getBytes(StandardCharsets.UTF_8).length));
            } catch (IOException | IllegalArgumentException error) {
                return ToolSupport.failure("MEMORY_WRITE_FAILED", safeMessage(error));
            }
        }

        synchronized Map<String, Object> edit(String value, String oldText, String newText) {
            if (oldText.isEmpty()) {
                return ToolSupport.failure("MEMORY_EDIT_FAILED", "old_text must not be empty");
            }
            try {
                Path target = existingFile(value);
                String content = Files.readString(target, StandardCharsets.UTF_8);
                int first = content.indexOf(oldText);
                if (first < 0) {
                    return ToolSupport.failure("MEMORY_EDIT_FAILED", "old_text not found");
                }
                if (content.indexOf(oldText, first + oldText.length()) >= 0) {
                    return ToolSupport.failure("MEMORY_EDIT_AMBIGUOUS", "old_text occurs more than once");
                }
                String updated = content.substring(0, first) + newText + content.substring(first + oldText.length());
                if (updated.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
                    return ToolSupport.failure("MEMORY_TOO_LARGE", "memory file exceeds 1 MiB");
                }
                atomicWrite(target, updated);
                return ToolSupport.success(Map.of("path", relative(target), "replacements", 1));
            } catch (IOException | IllegalArgumentException error) {
                return ToolSupport.failure("MEMORY_EDIT_FAILED", safeMessage(error));
            }
        }

        synchronized Map<String, Object> search(String query, int maxResults) {
            if (query.isEmpty()) {
                return ToolSupport.failure("MEMORY_SEARCH_FAILED", "query must not be empty");
            }
            try (Stream<Path> paths = Files.walk(root)) {
                List<Map<String, Object>> matches = new ArrayList<>();
                List<Path> files = paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                        .filter(path -> !Files.isSymbolicLink(path)).sorted(Comparator.comparing(Path::toString))
                        .limit(MAX_FILES_SCANNED).toList();
                for (Path file : files) {
                    Path real = file.toRealPath();
                    if (!real.startsWith(root.toRealPath()) || Files.size(real) > MAX_BYTES) {
                        continue;
                    }
                    List<String> lines = Files.readAllLines(real, StandardCharsets.UTF_8);
                    for (int line = 0; line < lines.size() && matches.size() < maxResults; line++) {
                        if (lines.get(line).contains(query)) {
                            matches.add(Map.of("path", relative(real), "line", line,
                                    "snippet", lines.get(line)));
                        }
                    }
                    if (matches.size() >= maxResults) {
                        break;
                    }
                }
                return ToolSupport.success(Map.of("matches", matches, "truncated", matches.size() >= maxResults));
            } catch (IOException error) {
                return ToolSupport.failure("MEMORY_SEARCH_FAILED", safeMessage(error));
            }
        }

        private Path existingFile(String value) throws IOException {
            Path target = lexical(value);
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                throw new IllegalArgumentException("memory path is not a regular file");
            }
            Path real = target.toRealPath();
            if (!real.startsWith(root.toRealPath())) {
                throw new IllegalArgumentException("memory path escapes its root");
            }
            return real;
        }

        private Path forWrite(String value) throws IOException {
            Path target = lexical(value);
            if (Files.isSymbolicLink(target)) {
                throw new IllegalArgumentException("symbolic-link targets are not writable");
            }
            Path parent = target.getParent();
            Files.createDirectories(parent);
            if (!parent.toRealPath().startsWith(root.toRealPath())) {
                throw new IllegalArgumentException("memory path escapes its root through a symbolic link");
            }
            return target;
        }

        private Path lexical(String value) {
            Path relative = Path.of(value == null || value.isBlank() ? "MEMORY.md" : value.strip());
            if (relative.isAbsolute()) {
                throw new IllegalArgumentException("absolute memory paths are not allowed");
            }
            Path target = root.resolve(relative).normalize();
            if (!target.startsWith(root)) {
                throw new IllegalArgumentException("memory path escapes its root");
            }
            return target;
        }

        private void atomicWrite(Path target, String content) throws IOException {
            Path temporary = Files.createTempFile(target.getParent(), ".memory-", ".tmp");
            try {
                Files.writeString(temporary, content, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temporary);
            }
        }

        private String relative(Path path) {
            return root.relativize(path.toAbsolutePath().normalize()).toString().replace(
                    path.getFileSystem().getSeparator(), "/");
        }

        private static String safeMessage(Exception error) {
            return error.getMessage() == null ? "memory operation failed" : error.getMessage();
        }
    }
}
