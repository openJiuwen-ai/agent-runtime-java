/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubPackageDownloader;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Synchronises the prebuilt skills of an instance into a workspace's {@code skills/} directory (port of the
 * relevant part of the Python {@code SkillPrebuiltSynchronizer}).
 *
 * <p>A {@code skill_prebuilt_template} row names a skill, a {@code package_url} and optionally a
 * {@code source_id}, {@code version_id} and a {@code data.sha256}. A row with {@code source_id},
 * {@code skill_id} and {@code version_id} is the provider path; a row with an {@code http(s)}
 * {@code package_url} is the URL path. The URL path downloads the archive over the same host whitelist and
 * archive bounds as the Hub packages, checks the checksum when the row carries one, reads the skill name from
 * the {@code SKILL.md} frontmatter, installs it as {@code skills/<name>} and records it in
 * {@code skills_state.json} with {@code source_type: prebuilt}. A skill whose recorded origin, checksum and
 * version still match is kept without another download. Prebuilt records of the workspace whose skill id is
 * no longer referenced are removed with their directory.
 *
 * <p>The provider path goes through the Python {@code SkillManager}'s skill provider API, which the Java
 * runtime does not have; such a row is reported as failed with {@code provider_unsupported} and the rest of
 * the rows continue.
 *
 * @since 2026-12-23
 */
public final class PrebuiltSkillInstaller {
    private static final Logger LOG = LoggerFactory.getLogger(PrebuiltSkillInstaller.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path skillsDir;
    private final HubPackageDownloader downloader;
    private final HubClient client;
    private final SkillState state;

    /**
     * Creates the synchroniser of one workspace.
     *
     * @param workspace the workspace directory, holding {@code skills/}
     * @param settings the Hub settings, for the download host whitelist
     * @param client the Hub client, for its byte fetcher
     */
    public PrebuiltSkillInstaller(Path workspace, HubSettings settings, HubClient client) {
        this.skillsDir = workspace.toAbsolutePath().normalize().resolve("skills");
        this.downloader = new HubPackageDownloader(settings, client.byteFetcher());
        this.client = client;
        this.state = new SkillState(skillsDir);
    }

    /** The outcome of one row. */
    public record Result(String skillId, String skillName, boolean isOk, String error) {
    }

    /**
     * Synchronises the prebuilt rows of an instance into the workspace.
     *
     * @param rows the {@code skill_prebuilt_template} rows
     * @return one result per row, and the installed names
     */
    public List<Result> sync(List<Map<String, Object>> rows) {
        try {
            Files.createDirectories(skillsDir);
        } catch (IOException error) {
            return List.of(new Result("", "", false, "skills directory cannot be created: " + error.getMessage()));
        }
        List<Result> results = new ArrayList<>();
        Set<String> referenced = new java.util.LinkedHashSet<>();
        for (Map<String, Object> row : rows == null ? List.<Map<String, Object>>of() : rows) {
            if (row == null || Boolean.FALSE.equals(row.get("enabled"))) {
                continue;
            }
            Item item = item(row);
            if (item.id().isEmpty()) {
                continue;
            }
            referenced.add(item.id());
            if (!item.sourceId().isEmpty() && !item.versionId().isEmpty()) {
                results.add(new Result(item.id(), "", false,
                        "provider_unsupported: provider install is not available in the Java runtime"));
                continue;
            }
            if (!item.packageUrl().startsWith("http://") && !item.packageUrl().startsWith("https://")) {
                results.add(new Result(item.id(), "", false,
                        "invalid_template: package_url must be an http(s) URL"));
                continue;
            }
            try {
                results.add(install(item));
            } catch (RuntimeException | IOException error) {
                LOG.warn("[skill_prebuilt] sync failed id={} source={}: {}", item.id(), item.packageUrl(),
                        error.getMessage());
                results.add(new Result(item.id(), "", false,
                        error.getMessage() == null ? "sync_failed" : error.getMessage()));
            }
        }
        removeStale(referenced);
        return results;
    }

    private Result install(Item item) throws IOException {
        Optional<Map<String, Object>> known = state.findBySkillId(item.id());
        if (known.isPresent() && reusable(known.get(), item)) {
            return new Result(item.id(), text(known.get().get("name")), true, null);
        }
        downloader.assertHostAllowed(item.packageUrl());
        byte[] archive = client.byteFetcher().get(item.packageUrl());
        if (!item.sha256().isEmpty() && !sha256(archive).equals(item.sha256().toLowerCase(Locale.ROOT))) {
            return new Result(item.id(), "", false, "download_failed: artifact sha256 does not match");
        }
        Path staging = Files.createTempDirectory(skillsDir, ".prebuilt-");
        try {
            downloader.extract(archive, staging);
            Path skillDir = locateSkillDir(staging);
            if (skillDir == null) {
                return new Result(item.id(), "", false, "invalid_package: missing SKILL.md");
            }
            Map<String, Object> meta = frontmatter(skillDir.resolve("SKILL.md"));
            String rawName = text(meta.get("name"));
            String skillName = rawName.isEmpty() ? skillDir.getFileName().toString() : rawName;
            if (!safeName(skillName)) {
                return new Result(item.id(), "", false, "invalid_package: unsafe skill name " + skillName);
            }
            Path destination = skillsDir.resolve(skillName);
            Optional<Map<String, Object>> byName = state.findByName(skillName);
            if (Files.exists(destination) && (byName.isEmpty()
                    || !"prebuilt".equals(text(byName.get().get("source_type"))))) {
                return new Result(item.id(), skillName, false, "skill_name_conflict: " + skillName);
            }
            if (Files.exists(destination)) {
                deleteTree(destination);
            }
            copyTree(skillDir, destination);
            String previousName = known.map(record -> text(record.get("name"))).orElse("");
            if (!previousName.isEmpty() && !previousName.equals(skillName)) {
                deleteTree(skillsDir.resolve(previousName));
                state.remove(previousName);
            }
            installRecord(item, skillName, text(meta.get("version")));
            return new Result(item.id(), skillName, true, null);
        } finally {
            deleteTree(staging);
        }
    }

    /**
     * A recorded skill stays when its origin, checksum and version still match the row.
     *
     * @param record the installed record of the skill
     * @param item the skill as the template lists it
     * @return whether the installed skill may stay in place
     */
    private boolean reusable(Map<String, Object> record, Item item) {
        if (!"prebuilt".equals(text(record.get("source_type")))) {
            return false;
        }
        String name = text(record.get("name"));
        if (name.isEmpty() || !Files.isRegularFile(skillsDir.resolve(name).resolve("SKILL.md"))) {
            return false;
        }
        if (!item.packageUrl().equals(text(record.get("origin")))) {
            return false;
        }
        if (!item.versionId().isEmpty() && !item.versionId().equals(text(record.get("version_id")))) {
            return false;
        }
        if (!item.sha256().isEmpty()) {
            Object verification = record.get("verification");
            String recorded = verification instanceof Map<?, ?> values
                    ? text(values.get("checksum_sha256")).toLowerCase(Locale.ROOT) : "";
            if (!item.sha256().toLowerCase(Locale.ROOT).equals(recorded)) {
                return false;
            }
        }
        return true;
    }

    private void installRecord(Item item, String skillName, String metaVersion) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("name", skillName);
        record.put("entity_dir", skillName);
        record.put("source_type", "prebuilt");
        record.put("origin", item.packageUrl());
        record.put("source", "");
        record.put("version", !metaVersion.isEmpty() ? metaVersion : item.versionId());
        record.put("skill_id", item.id());
        if (!item.sourceId().isEmpty()) {
            record.put("source_id", item.sourceId());
        }
        if (!item.versionId().isEmpty()) {
            record.put("version_id", item.versionId());
        }
        record.put("enabled", true);
        String now = Instant.now().toString();
        record.put("installed_at", now);
        record.put("updated_at", now);
        if (!item.sha256().isEmpty()) {
            record.put("verification", Map.of("checksum_sha256", item.sha256().toLowerCase(Locale.ROOT)));
        }
        state.put(record);
    }

    /**
     * Removes the prebuilt skills of the workspace that the template no longer references.
     *
     * @param referenced the ids of the skills the template still references
     */
    private void removeStale(Set<String> referenced) {
        for (Map<String, Object> record : state.records()) {
            if (!"prebuilt".equals(text(record.get("source_type")))) {
                continue;
            }
            String skillId = text(record.get("skill_id"));
            if (skillId.isEmpty() || referenced.contains(skillId)) {
                continue;
            }
            String name = text(record.get("name"));
            if (!name.isEmpty()) {
                deleteTree(skillsDir.resolve(name));
                state.remove(name);
                LOG.info("[skill_prebuilt] removed skill no longer referenced: id={} name={}", skillId, name);
            }
        }
    }

    private static Path locateSkillDir(Path staging) throws IOException {
        if (Files.isRegularFile(staging.resolve("SKILL.md"))) {
            return staging;
        }
        try (Stream<Path> children = Files.list(staging)) {
            List<Path> entries = children.toList();
            if (entries.size() == 1 && Files.isDirectory(entries.get(0))
                    && Files.isRegularFile(entries.get(0).resolve("SKILL.md"))) {
                return entries.get(0);
            }
        }
        try (Stream<Path> walk = Files.walk(staging, 3)) {
            return walk.filter(path -> path.getFileName().toString().equals("SKILL.md"))
                    .filter(Files::isRegularFile).map(Path::getParent).findFirst().orElse(null);
        }
    }

    private static Map<String, Object> frontmatter(Path skillFile) {
        Map<String, Object> meta = new LinkedHashMap<>();
        try {
            String content = Files.readString(skillFile, StandardCharsets.UTF_8);
            if (!content.startsWith("---")) {
                return meta;
            }
            int end = content.indexOf("\n---", 3);
            if (end < 0) {
                return meta;
            }
            for (String line : content.substring(3, end).split("\n")) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    meta.putIfAbsent(line.substring(0, colon).strip(),
                            line.substring(colon + 1).strip().replaceAll("^[\"']|[\"']$", ""));
                }
            }
        } catch (IOException error) {
            // A skill without a readable SKILL.md keeps the directory name.
        }
        return meta;
    }

    private static boolean safeName(String name) {
        return !name.isEmpty() && !name.equals(".") && !name.equals("..") && name.length() <= 128
                && name.matches("[A-Za-z0-9._-]+");
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static void copyTree(Path source, Path destination) throws IOException {
        Files.createDirectories(destination);
        try (Stream<Path> walk = Files.walk(source)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                Path target = destination.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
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
                    // Left for the next cleanup.
                }
            });
        } catch (IOException ignored) {
            // Nothing more can be done here.
        }
    }

    private record Item(String id, String packageUrl, String sourceId, String versionId, String sha256) {
    }

    private static Item item(Map<String, Object> row) {
        String packageUrl = text(row.get("package_url"));
        Object dataRaw = row.get("data");
        Map<?, ?> data = dataRaw instanceof Map<?, ?> values ? values : Map.of();
        String sourceId = !text(row.get("source_id")).isEmpty() ? text(row.get("source_id"))
                : text(data.get("source_id"));
        String versionId = !text(row.get("version_id")).isEmpty() ? text(row.get("version_id"))
                : text(data.get("version_id"));
        String sha = text(data.get("sha256"));
        if (sha.isEmpty()) {
            sha = text(row.get("sha256"));
        }
        String id = text(row.get("skill_id"));
        return new Item(id, packageUrl, sourceId, versionId, sha);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
