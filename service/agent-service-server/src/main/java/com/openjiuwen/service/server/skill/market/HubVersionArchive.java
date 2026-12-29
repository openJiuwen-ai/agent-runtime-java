/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.server.skill.SkillVersions;
import com.openjiuwen.service.server.skill.FileTrees;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * What the version archive of an installed skill tells about its origin in the hub. The archive is the directory
 * {@code .archive} of the skill, and its format is shared with the Python kernel.
 *
 * <p>Source of the format: {@code jiuwenswarm/server/runtime/skill/archive_store.py} of
 * <a href="https://gitcode.com/openJiuwen/jiuwenswarm">jiuwenswarm</a> (code repository) at {@code f30533dc}.
 *
 * @param assetId the installed asset
 * @param version its version
 * @since 2026-12-28
 */
record HubVersionArchive(String assetId, String version) {
    private static final Logger log = LoggerFactory.getLogger(HubVersionArchive.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DIRECTORY = ".archive";
    private static final String INDEX = "versions/index.json";
    private static final int SCHEMA_VERSION = 2;

    /** The form Python writes; the versions of a skill are sorted by this text. */
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSSxxx",
            Locale.ROOT);

    /**
     * Reads the archive of a skill.
     *
     * @param skill directory of the skill
     * @return what it tells, empty when the skill does not come from the hub or its archive is damaged
     */
    static Optional<HubVersionArchive> read(Path skill) {
        Path index = skill.resolve(DIRECTORY).resolve(INDEX);
        if (!Files.isRegularFile(index)) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(Files.readAllBytes(index));
            HubVersionArchive archive = new HubVersionArchive(root.path("installed_asset_id").asText("").strip(),
                    root.path("current_version").asText("").strip());
            boolean isComplete = root.path("versions").isArray() && root.path("installed_asset_id").isTextual()
                    && !archive.assetId().isEmpty() && !archive.version().isEmpty();
            return isComplete ? Optional.of(archive) : Optional.empty();
        } catch (IOException error) {
            log.warn("The version archive of a skill is damaged, skill={}", skill.getFileName());
            return Optional.empty();
        }
    }

    /**
     * Finds the installed skill of an asset. Its name may differ from the one the asset has now.
     *
     * @param roots skill directories in order of precedence
     * @param assetId the asset
     * @return directory of the skill
     */
    static Optional<Path> find(List<Path> roots, String assetId) {
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (DirectoryStream<Path> skills = Files.newDirectoryStream(root,
                    child -> !child.getFileName().toString().startsWith("."))) {
                for (Path skill : skills) {
                    if (read(skill).filter(archive -> archive.assetId().equals(assetId)).isPresent()) {
                        return Optional.of(skill);
                    }
                }
            } catch (IOException | DirectoryIteratorException error) {
                log.warn("Cannot read a skills directory, directory={}", root, error);
            }
        }
        return Optional.empty();
    }

    /**
     * Writes the archive of a skill that is installed for the first time: a full copy of this version, the index and
     * the proof of origin.
     *
     * @param skill unpacked skill without an archive
     * @param scratch path on the same file system that does not exist yet
     * @param hubUrl base address of the hub
     * @param packageChecksum checksum of the package
     * @throws IOException when a file cannot be written
     */
    void write(Path skill, Path scratch, String hubUrl, String packageChecksum) throws IOException {
        String storageId = "ver-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        // Copied next to the skill first: a tree cannot be copied into itself.
        FileTrees.copy(skill, scratch);
        String checksum = SkillVersions.checksum(skill);
        Path contents = Files.createDirectories(skill.resolve(DIRECTORY).resolve("versions/content"));
        Files.move(scratch, contents.resolve(storageId));
        String now = now();

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("version", version);
        entry.put("storage_id", storageId);
        entry.put("source", "skillhub");
        entry.put("checksum_sha256", checksum);
        entry.put("created_at", now);
        entry.put("updated_at", now);
        Map<String, Object> index = new LinkedHashMap<>();
        index.put("schema_version", SCHEMA_VERSION);
        index.put("current_version", version);
        index.put("installed_asset_id", assetId);
        index.put("versions", List.of(entry));
        index.put("remote_asset_id", null);
        index.put("last_published_version", null);
        index.put("updated_at", now);
        writeJson(skill.resolve(DIRECTORY).resolve(INDEX), index);

        Map<String, Object> origin = new LinkedHashMap<>();
        origin.put("hub_url", hubUrl);
        origin.put("asset_id", assetId);
        origin.put("version", version);
        origin.put("artifact_sha256", packageChecksum);
        origin.put("content_sha256", checksum);
        origin.put("kind", "skill");
        writeJson(skill.resolve(DIRECTORY).resolve("hub-provenance.json"), origin);
    }

    private static void writeJson(Path file, Map<String, Object> content) throws IOException {
        Files.write(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(content));
    }

    /**
     * Reads the clock for the time stamps of the archive and of the skill records.
     *
     * @return the current time as Python writes it
     */
    static String now() {
        return OffsetDateTime.now(ZoneOffset.UTC).format(TIME);
    }
}
