/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import java.io.IOException;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The files of one skill, for the files tab of the WebUI.
 *
 * @since 2026-12-23
 */
final class SkillFiles {

    /** Business code of a path that must not be read. */
    static final String CODE_UNSAFE_PATH = "SKILL_UNSAFE_PATH";

    /** Business code of a missing skill or file. */
    static final String CODE_NOT_FOUND = "SKILL_NOT_FOUND";

    /** Larger files are offered as a download. */
    static final int MAX_PREVIEW_BYTES = 512 * 1024;

    private static final int BINARY_PROBE_BYTES = 8192;
    private static final String PATH = "path";
    private static final String SIZE = "size";
    private static final String MIME_TYPE = "mime_type";
    private static final String TYPE = "type";
    private static final String PLAIN = "text/plain";

    /** Suffixes shown as text. The JDK's own table is used for the others and differs between JDK versions. */
    private static final Map<String, String> TEXT_TYPES = Map.ofEntries(Map.entry(".md", "text/markdown"),
            Map.entry(".markdown", "text/markdown"), Map.entry(".txt", PLAIN), Map.entry(".log", PLAIN),
            Map.entry(".ini", PLAIN), Map.entry(".cfg", PLAIN), Map.entry(".conf", PLAIN), Map.entry(".env", PLAIN),
            Map.entry(".bat", PLAIN), Map.entry(".ps1", PLAIN), Map.entry(".json", "application/json"),
            Map.entry(".yaml", "application/yaml"), Map.entry(".yml", "application/yaml"),
            Map.entry(".toml", "application/toml"), Map.entry(".sql", "application/sql"),
            Map.entry(".xml", "application/xml"), Map.entry(".html", "text/html"), Map.entry(".htm", "text/html"),
            Map.entry(".css", "text/css"), Map.entry(".js", "text/javascript"), Map.entry(".jsx", "text/javascript"),
            Map.entry(".ts", "text/typescript"), Map.entry(".tsx", "text/typescript"),
            Map.entry(".py", "text/x-python"), Map.entry(".sh", "text/x-sh"), Map.entry(".csv", "text/csv"),
            Map.entry(".tsv", "text/tab-separated-values"), Map.entry(".svg", "image/svg+xml"));

    private SkillFiles() {
    }

    /**
     * Lists the files and directories of a skill. Links and the version archive are left out.
     *
     * @param skillDirectory the skill
     * @return the entries, sorted by path
     * @throws IOException when the directory cannot be read
     */
    static List<Map<String, Object>> list(Path skillDirectory) throws IOException {
        Path root = skillDirectory.toRealPath();
        List<Map<String, Object>> entries = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                if (directory.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                if (FileTrees.isLink(attributes) || directory.equals(root.resolve(SkillDocument.ARCHIVE))) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                entries.add(entry(relative(root, directory), "directory", null, null));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile()) {
                    entries.add(entry(relative(root, file), "file", attributes.size(), mimeType(file)));
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException error) {
                return FileVisitResult.CONTINUE;
            }
        });
        entries.sort(Comparator.comparing(entry -> entry.get(PATH).toString().toLowerCase(Locale.ROOT)));
        return entries;
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace(path.getFileSystem().getSeparator(), "/");
    }

    private static Map<String, Object> entry(String path, String type, Long size, String mimeType) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put(PATH, path);
        entry.put(TYPE, type);
        entry.put(SIZE, size);
        entry.put(MIME_TYPE, mimeType);
        return entry;
    }

    /**
     * Reads one file of a skill.
     *
     * @param skillDirectory the skill
     * @param requested path relative to the skill
     * @return the file
     * @throws IOException when the file cannot be read
     * @throws SkillPackageException when the path is missing, leaves the skill or is not a plain file
     */
    static SkillFile read(Path skillDirectory, String requested) throws IOException {
        Path root = skillDirectory.toRealPath();
        String normalized = requested.replace('\\', '/');
        Path candidate = resolve(root, normalized);
        if (!Files.exists(candidate)) {
            throw new SkillPackageException(CODE_NOT_FOUND, "File not found: " + normalized, null, null);
        }
        // The real path decides: a link inside the skill may point anywhere.
        Path real = candidate.toRealPath();
        if (!real.startsWith(root) || real.startsWith(root.resolve(SkillDocument.ARCHIVE))
                || !Files.isRegularFile(real, LinkOption.NOFOLLOW_LINKS) || isHardLinked(real)) {
            throw unsafe();
        }
        String mimeType = mimeType(real);
        long size = Files.size(real);
        Map<String, Object> fields = entry(relative(root, candidate), "file", size, mimeType);
        return new SkillFile(real, fields,
                isText(real, mimeType) && size <= MAX_PREVIEW_BYTES ? decode(real) : Optional.empty());
    }

    private static Path resolve(Path root, String requested) {
        boolean isDrivePath = requested.length() > 1 && requested.charAt(1) == ':';
        if (requested.isEmpty() || requested.startsWith("/") || isDrivePath
                || List.of(requested.split("/")).contains("..")) {
            throw unsafe();
        }
        try {
            Path candidate = root.resolve(requested).normalize();
            if (candidate.equals(root) || !candidate.startsWith(root)) {
                throw unsafe();
            }
            return candidate;
        } catch (InvalidPathException error) {
            throw unsafe();
        }
    }

    /**
     * A hard link shares its content with a file elsewhere, which no path comparison can see.
     *
     * @param file the file that is checked
     * @return whether the file is a hard link to a file elsewhere
     * @throws IOException when the file attributes cannot be read
     */
    private static boolean isHardLinked(Path file) throws IOException {
        return file.getFileSystem().supportedFileAttributeViews().contains("unix")
                && Files.getAttribute(file, "unix:nlink") instanceof Integer count && count > 1;
    }

    private static SkillPackageException unsafe() {
        return new SkillPackageException(CODE_UNSAFE_PATH, "The path does not name a readable file of the skill", null,
                null);
    }

    private static String mimeType(Path file) {
        String known = TEXT_TYPES.get(SkillDocument.suffix(file));
        if (known != null) {
            return known;
        }
        String guessed = URLConnection.guessContentTypeFromName(file.getFileName().toString());
        return guessed == null ? "application/octet-stream" : guessed;
    }

    private static boolean isText(Path file, String mimeType) {
        return mimeType.startsWith("text/") || TEXT_TYPES.containsKey(SkillDocument.suffix(file));
    }

    private static Optional<String> decode(Path file) throws IOException {
        byte[] content;
        try (var input = Files.newInputStream(file)) {
            content = input.readNBytes(MAX_PREVIEW_BYTES + 1);
        }
        if (content.length > MAX_PREVIEW_BYTES) {
            return Optional.empty();
        }
        for (int index = 0; index < Math.min(content.length, BINARY_PROBE_BYTES); index++) {
            if (content[index] == 0) {
                return Optional.empty();
            }
        }
        try {
            return Optional.of(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content)).toString());
        } catch (CharacterCodingException ignored) {
            // Not UTF-8, so it is offered as a download like any binary file.
            return Optional.empty();
        }
    }

    /**
     * One file of a skill.
     *
     * @param path real path
     * @param fields {@code path}, {@code type}, {@code size} and {@code mime_type} as the WebUI expects them
     * @param text the content, empty when it cannot be shown as text
     */
    record SkillFile(Path path, Map<String, Object> fields, Optional<String> text) {
    }
}
