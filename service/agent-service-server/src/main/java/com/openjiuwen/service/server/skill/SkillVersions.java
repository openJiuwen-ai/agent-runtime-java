/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * The archived versions of a skill in {@code .archive/versions}. A version is added when a skill of the hub is
 * installed, here or by the Python kernel; this class shows the versions and renews the entry of one whose content a
 * rebuild has replaced.
 *
 * <p>Source of the format: {@code jiuwenswarm/server/runtime/skill/archive_store.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @since 2026-12-28
 */
public final class SkillVersions {
    private static final String CODE_NOT_FOUND = "SKILL_VERSION_NOT_FOUND";
    private static final String CODE_INVALID = "SKILL_VERSION_CONTENT_INVALID";
    private static final String VERSION = "version";
    private static final String CREATED_AT = "created_at";
    private static final String UPDATED_AT = "updated_at";
    private static final String INDEX = "index.json";
    private static final String SCHEMA = "schema_version";
    private static final int SCHEMA_VERSION = 2;
    private static final String CACHE_DIRECTORY = "__pycache__";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ObjectNode root;
    private final Path contents;
    private final String current;
    private final List<ObjectNode> entries;

    private SkillVersions(ObjectNode root, Path contents, String current, List<ObjectNode> entries) {
        this.root = root;
        this.contents = contents;
        this.current = current;
        this.entries = entries;
    }

    /**
     * Reads the versions of a skill.
     *
     * @param skillDirectory the skill
     * @return its versions, none when it has no archive
     * @throws SkillPackageException when the index of the archive is damaged
     */
    public static SkillVersions of(Path skillDirectory) {
        Path versions = skillDirectory.resolve(SkillDocument.ARCHIVE).resolve("versions");
        Path index = versions.resolve(INDEX);
        List<ObjectNode> entries = new ArrayList<>();
        if (!Files.isRegularFile(index)) {
            return new SkillVersions(MAPPER.createObjectNode(), versions.resolve("content"), "", entries);
        }
        JsonNode document;
        try {
            document = MAPPER.readTree(Files.readAllBytes(index));
        } catch (IOException error) {
            throw damaged("版本索引损坏或无法解析");
        }
        if (!(document instanceof ObjectNode root) || !root.path("versions").isMissingNode()
                && !root.path("versions").isNull() && !root.path("versions").isArray()) {
            throw damaged("版本索引根节点必须是对象");
        }
        root.path("versions").forEach(entry -> {
            if (entry instanceof ObjectNode version && !text(version, VERSION).isEmpty()) {
                entries.add(version);
            }
        });
        entries.sort(Comparator.comparing((ObjectNode entry) -> text(entry, CREATED_AT)).reversed());
        return new SkillVersions(root, versions.resolve("content"), text(root, "current_version"), entries);
    }

    /**
     * Returns the version the archive names as the current one.
     *
     * @return the version of the working copy, empty when the archive names none
     */
    public Optional<String> current() {
        return current.isEmpty() ? Optional.empty() : Optional.of(current);
    }

    /**
     * Builds the answer of {@code skills.versions.list}, the newest version first.
     *
     * @param name name of the skill
     * @return the answer
     */
    Map<String, Object> list(String name) {
        if (!entries.isEmpty() && !current.isEmpty()
                && entries.stream().noneMatch(entry -> current.equals(text(entry, VERSION)))) {
            throw damaged("默认版本 " + current + " 不在 versions[] 中");
        }
        List<Map<String, Object>> versions = entries.stream().map(this::describe).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("name", name);
        result.put("default_version", versions.isEmpty() || current.isEmpty() ? null : current);
        result.put("versions", versions);
        return result;
    }

    private Map<String, Object> describe(JsonNode entry) {
        Map<String, Object> version = new LinkedHashMap<>();
        version.put(VERSION, text(entry, VERSION));
        version.put("is_default", current.equals(text(entry, VERSION)));
        version.put("source", text(entry, "source").isEmpty() ? "skillhub" : text(entry, "source"));
        version.put("available", copyOf(entry).isPresent());
        version.put(CREATED_AT, text(entry, CREATED_AT));
        version.put(UPDATED_AT, text(entry, UPDATED_AT));
        return version;
    }

    /**
     * Returns the directory of an archived version.
     *
     * @param version requested version
     * @return the directory, inside the archive and with a {@code SKILL.md}
     * @throws SkillPackageException when there is no such version or its copy is missing
     */
    public Path directoryOf(String version) {
        return copyOf(require(version)).orElseThrow(
                () -> new SkillPackageException(CODE_NOT_FOUND, "版本副本缺失: " + version, null, null));
    }

    private ObjectNode require(String version) {
        return entries.stream().filter(entry -> version.equals(text(entry, VERSION))).findFirst()
                .orElseThrow(() -> new SkillPackageException(CODE_NOT_FOUND, "未找到本地版本: " + version, null, null));
    }

    /**
     * Renews checksum and time of a version whose content was replaced, and writes the index. The current version and
     * keys this class does not know stay.
     *
     * @param version version of the replaced content
     * @param now time of the change in the ISO 8601 form of the index
     * @throws IOException when the content cannot be read or the index cannot be written
     * @throws SkillPackageException when there is no such version or its copy is missing
     */
    public void touch(String version, String now) throws IOException {
        ObjectNode entry = require(version);
        entry.put("checksum_sha256", checksum(directoryOf(version)));
        entry.put(UPDATED_AT, now);
        if (root.path(SCHEMA).asInt() == 0) {
            root.put(SCHEMA, SCHEMA_VERSION);
        }
        root.put(UPDATED_AT, now);
        Path directory = contents.getParent();
        FileTrees.replaceFile(directory.resolve(INDEX), MAPPER.writerWithDefaultPrettyPrinter()
                .writeValueAsBytes(root), directory);
    }

    /**
     * Identifies the content of a skill as the Python kernel does (its checksum algorithm 2): paths and bytes of all
     * files without the version archive, links and what Python compiles.
     *
     * @param content directory of a skill or of a version, may be missing
     * @return the SHA-256 in hexadecimal digits
     * @throws IOException when a file cannot be read
     */
    public static String checksum(Path content) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("Every Java platform has SHA-256", error);
        }
        // Python sorts by code point, which is the order of the UTF-8 bytes but not that of Java strings.
        SortedMap<byte[], Path> files = new TreeMap<>(Arrays::compareUnsigned);
        if (Files.isDirectory(content)) {
            collectFiles(content.toRealPath(), files);
        }
        for (Map.Entry<byte[], Path> file : files.entrySet()) {
            digest.update(file.getKey());
            digest.update((byte) 0);
            Files.copy(file.getValue(), new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            digest.update((byte) 0);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void collectFiles(Path content, SortedMap<byte[], Path> files) throws IOException {
        Files.walkFileTree(content, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                String name = String.valueOf(directory.getFileName());
                boolean isSkipped = !directory.equals(content) && (FileTrees.isLink(attributes)
                        || SkillDocument.ARCHIVE.equals(name) || CACHE_DIRECTORY.equals(name));
                return isSkipped ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                if (attributes.isRegularFile() && !".pyc".equals(SkillDocument.suffix(file))) {
                    String path = content.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                    files.put(path.getBytes(StandardCharsets.UTF_8), file);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * The index is only a file of the skill, so the directory it names must be a plain child of the archive.
     *
     * @param entry the index entry of the version
     * @return the directory of the archived copy, or empty when it is missing, not a plain child or without a
     *     {@code SKILL.md}
     */
    private Optional<Path> copyOf(JsonNode entry) {
        String id = text(entry, "storage_id");
        try {
            Path copy = contents.resolve(id).normalize();
            boolean isChild = !id.isEmpty() && contents.normalize().equals(copy.getParent());
            return isChild && Files.isDirectory(copy, LinkOption.NOFOLLOW_LINKS)
                    && Files.isRegularFile(copy.resolve(SkillDocument.FILE_NAME), LinkOption.NOFOLLOW_LINKS)
                    ? Optional.of(copy) : Optional.empty();
        } catch (InvalidPathException error) {
            return Optional.empty();
        }
    }

    private static SkillPackageException damaged(String message) {
        return new SkillPackageException(CODE_INVALID, message, null, null);
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).isTextual() ? node.path(field).textValue().strip() : "";
    }
}
