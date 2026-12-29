/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Looks into a downloaded package without unpacking it. The hub wraps a skill in further directories that hold a
 * {@code plugin.yaml} and often the only {@code README.md}.
 *
 * @since 2026-12-28
 */
final class HubPackage {
    /** Most characters of a description taken from a package. */
    static final int MAX_DESCRIPTION = 200 * 1024;

    private static final int MAX_BYTES_PER_CHARACTER = 4;
    private static final int MAX_ENTRIES = 10_000;
    private static final int MAX_WRAPPERS = 20;
    private static final int MAX_WRAPPER_BYTES = 256 * 1024;
    private static final String SKILL_FILE = "SKILL.md";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private HubPackage() {
    }

    /**
     * Tells whether the wrapper of the package marks a skill pack.
     *
     * @param archive the package
     * @return true for a skill pack
     * @throws IOException when the file is no zip archive
     */
    static boolean isSkillPack(Path archive) throws IOException {
        try (ZipFile zip = open(archive)) {
            for (ZipEntry entry : files(zip).stream().filter(file -> "plugin.yaml".equals(fileName(file)))
                    .limit(MAX_WRAPPERS).toList()) {
                if (isPackTagged(read(zip, entry, MAX_WRAPPER_BYTES))) {
                    return true;
                }
            }
            return false;
        }
    }

    private static boolean isPackTagged(String wrapper) {
        try {
            JsonNode tags = YAML.readTree(wrapper).path("metadata").path("tags");
            return tags.isArray() && HubValues.isPackTag(YAML.convertValue(tags, List.class));
        } catch (IOException ignored) {
            // An unreadable wrapper marks nothing.
            return false;
        }
    }

    /**
     * Reads the text that describes the skill: the {@code README.md} of the skill, else the one of the package, else
     * the body of {@code SKILL.md}.
     *
     * @param archive the package
     * @param scratch existing directory for a temporary file
     * @return the text, empty when there is none
     * @throws IOException when the archive cannot be read
     */
    static String description(Path archive, Path scratch) throws IOException {
        try (ZipFile zip = open(archive)) {
            List<ZipEntry> files = files(zip);
            Optional<ZipEntry> skill = files.stream().filter(file -> SKILL_FILE.equals(fileName(file))).findFirst()
                    .or(() -> files.stream().filter(file -> SKILL_FILE.equalsIgnoreCase(fileName(file))).findFirst());
            String directory = skill.map(HubPackage::directory).orElse("");
            // A stable sort: the shallowest comes first in each of the two groups.
            List<ZipEntry> readmes = files.stream().filter(file -> "readme.md".equalsIgnoreCase(fileName(file)))
                    .sorted(Comparator.comparing((ZipEntry file) -> !path(file).startsWith(directory))).toList();
            for (ZipEntry readme : readmes.stream().limit(MAX_WRAPPERS).toList()) {
                String text = read(zip, readme, MAX_DESCRIPTION * MAX_BYTES_PER_CHARACTER).strip();
                if (!text.isEmpty()) {
                    return shortened(text);
                }
            }
            return skill.isPresent() ? shortened(body(zip, skill.get(), scratch)) : "";
        }
    }

    private static String body(ZipFile zip, ZipEntry skill, Path scratch) throws IOException {
        Files.writeString(scratch.resolve(SKILL_FILE), read(zip, skill, MAX_DESCRIPTION * MAX_BYTES_PER_CHARACTER));
        try {
            return SkillPackages.readManifest(scratch).body().strip();
        } catch (SkillPackageException ignored) {
            // Such a skill cannot be installed either, and the card shows its short description.
            return "";
        }
    }

    private static String shortened(String text) {
        return text.codePointCount(0, text.length()) <= MAX_DESCRIPTION ? text
                : text.substring(0, text.offsetByCodePoints(0, MAX_DESCRIPTION));
    }

    /**
     * Names that are not UTF-8 come out garbled, but the names looked for are ASCII.
     *
     * @param archive the package
     * @return the open archive, which the caller closes
     * @throws IOException when the file cannot be read or is no zip archive
     */
    private static ZipFile open(Path archive) throws IOException {
        return new ZipFile(archive.toFile(), StandardCharsets.ISO_8859_1);
    }

    /**
     * The files of an archive, the shallowest first. An archive with too many entries is refused when unpacked.
     *
     * @param zip the open package
     * @return the entries that are no directories, empty when there are too many entries
     */
    private static List<ZipEntry> files(ZipFile zip) {
        if (zip.size() > MAX_ENTRIES) {
            return List.of();
        }
        return Collections.list(zip.entries()).stream().map(ZipEntry.class::cast).filter(entry -> !entry.isDirectory())
                .sorted(Comparator.comparingLong((ZipEntry entry) -> path(entry).chars().filter(c -> c == '/').count())
                        .thenComparing(entry -> path(entry).toLowerCase(Locale.ROOT)))
                .toList();
    }

    private static String read(ZipFile zip, ZipEntry entry, int limit) throws IOException {
        try (InputStream content = zip.getInputStream(entry)) {
            return new String(content.readNBytes(limit), StandardCharsets.UTF_8);
        }
    }

    private static String path(ZipEntry entry) {
        return entry.getName().replace('\\', '/');
    }

    private static String fileName(ZipEntry entry) {
        return path(entry).substring(path(entry).lastIndexOf('/') + 1);
    }

    private static String directory(ZipEntry entry) {
        return path(entry).substring(0, path(entry).lastIndexOf('/') + 1);
    }
}
