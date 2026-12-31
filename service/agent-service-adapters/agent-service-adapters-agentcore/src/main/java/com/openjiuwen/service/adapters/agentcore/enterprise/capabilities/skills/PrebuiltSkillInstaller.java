/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.skills;

import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubClient;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubPackageDownloader;
import com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.experts.hub.HubSettings;
import com.openjiuwen.service.adapters.agentcore.harness.enterprise.PrebuiltSkillDownload;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillDirectoryLocks;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillManifest;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackages;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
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
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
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
 * <p>The provider path downloads through {@link PrebuiltSkillDownload} and never falls back to the
 * {@code package_url} of the row. Without such a download the row is reported as failed with
 * {@code provider_unsupported} and the rest of the rows continue.
 *
 * @since 2026-12-23
 */
public final class PrebuiltSkillInstaller {
    private static final Logger LOG = LoggerFactory.getLogger(PrebuiltSkillInstaller.class);
    private static final String PREBUILT = "prebuilt";
    private static final String STAGING_PREFIX = ".prebuilt-";
    private static final PrebuiltFailures FAILURES = new PrebuiltFailures(Clock.systemUTC());

    private final Path skillsDir;
    private final HubPackageDownloader downloader;
    private final HubClient client;
    private final SkillState state;
    private final PrebuiltSkillDownload sources;

    /**
     * Creates the synchroniser of one workspace without skill sources.
     *
     * @param workspace the workspace directory, holding {@code skills/}
     * @param settings the Hub settings, for the download host whitelist
     * @param client the Hub client, for its byte fetcher
     */
    public PrebuiltSkillInstaller(Path workspace, HubSettings settings, HubClient client) {
        this(workspace, settings, client, null);
    }

    /**
     * Creates the synchroniser of one workspace.
     *
     * @param workspace the workspace directory, holding {@code skills/}
     * @param settings the Hub settings, for the download host whitelist
     * @param client the Hub client, for its byte fetcher
     * @param sources downloads the rows that name a source, {@code null} when there is no access to sources
     */
    public PrebuiltSkillInstaller(Path workspace, HubSettings settings, HubClient client,
            PrebuiltSkillDownload sources) {
        this.skillsDir = workspace.toAbsolutePath().normalize().resolve("skills");
        this.downloader = new HubPackageDownloader(settings, client.byteFetcher());
        this.client = client;
        this.state = new SkillState(skillsDir);
        this.sources = sources;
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
            // Before JDK 20 createDirectories refuses a link to a directory (JDK-8294193).
            if (!Files.isDirectory(skillsDir)) {
                Files.createDirectories(skillsDir);
            }
        } catch (IOException error) {
            return List.of(new Result("", "", false, "skills directory cannot be created: " + error.getMessage()));
        }
        List<Item> items = new ArrayList<>();
        for (Map<String, Object> row : rows == null ? List.<Map<String, Object>>of() : rows) {
            if (row == null || Boolean.FALSE.equals(row.get("enabled"))) {
                continue;
            }
            Item item = item(row);
            if (item.id().isEmpty()) {
                continue;
            }
            items.add(item);
        }
        Set<String> referenced = items.stream().map(Item::id).collect(Collectors.toSet());
        List<Result> results = new ArrayList<>();
        for (Item item : items) {
            if (!item.namesSource() && !item.packageUrl().startsWith("http://")
                    && !item.packageUrl().startsWith("https://")) {
                results.add(new Result(item.id(), "", false,
                        "invalid_template: package_url must be an http(s) URL"));
                continue;
            }
            results.add(ensure(item, referenced));
        }
        removeStale(referenced);
        return results;
    }

    /**
     * Keeps, installs or renews the skill of one row. A row that failed a moment ago is not tried again.
     *
     * @param item the row to synchronise
     * @param referenced the ids of the skills the template still references
     * @return the outcome of the row; a failure is a result, not an exception
     */
    private Result ensure(Item item, Set<String> referenced) {
        Optional<Map<String, Object>> known = recorded(item);
        if (known.isPresent() && reusable(known.get(), item)) {
            return new Result(item.id(), text(known.get().get("name")), true, null);
        }
        if (item.namesSource() && sources == null) {
            return new Result(item.id(), "", false, "provider_unsupported: no access to skill sources");
        }
        Optional<Result> failed = FAILURES.recall(skillsDir, item);
        if (failed.isPresent()) {
            return failed.get();
        }
        Result result;
        try {
            result = item.namesSource() ? installFromSource(item, referenced) : install(item, referenced);
        } catch (RuntimeException | IOException error) {
            result = new Result(item.id(), "", false, error.getMessage() == null ? "sync_failed" : error.getMessage());
        }
        if (!result.isOk()) {
            LOG.warn("[SkillPrebuilt] sync failed id={} source_id={}: {}", item.id(), item.sourceId(), result.error());
            FAILURES.remember(skillsDir, item, result);
        }
        return result;
    }

    private Result installFromSource(Item item, Set<String> referenced) throws IOException {
        Path staging = Files.createTempDirectory(skillsDir, STAGING_PREFIX);
        try {
            PrebuiltSkillDownload.Download download = sources.fetch(item.sourceId(), item.id(), item.versionId(),
                    staging);
            Path skillDir = SkillPackages.unpack(download.archive(),
                    Files.createDirectory(staging.resolve("content")));
            SkillManifest manifest = SkillPackages.readPublishedManifest(skillDir);
            Map<String, Object> meta = manifest.frontMatter();
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("version", firstText(text(meta.get("version")), download.version(), item.versionId()));
            String author = firstText(download.author(), item.author(), authorOf(meta));
            details.put("author", author.isEmpty() ? sources.authorOf(item.sourceId(), item.id()) : author);
            details.put("fingerprint", download.fingerprint());
            details.put("verification", download.verification());
            return place(item, skillDir, manifest.name(), details, referenced);
        } finally {
            deleteTree(staging);
        }
    }

    private Result install(Item item, Set<String> referenced) throws IOException {
        downloader.assertHostAllowed(item.packageUrl());
        byte[] archive = client.byteFetcher().get(item.packageUrl());
        if (!item.sha256().isEmpty() && !sha256(archive).equals(item.sha256().toLowerCase(Locale.ROOT))) {
            return new Result(item.id(), "", false, "download_failed: artifact sha256 does not match");
        }
        Path staging = Files.createTempDirectory(skillsDir, STAGING_PREFIX);
        try {
            Path content = Files.createDirectory(staging.resolve("content"));
            downloader.extract(archive, content);
            Path skillDir = locateSkillDir(content);
            if (skillDir == null) {
                return new Result(item.id(), "", false, "invalid_package: missing SKILL.md");
            }
            Map<String, Object> meta = frontmatter(skillDir.resolve("SKILL.md"));
            String rawName = text(meta.get("name"));
            String skillName = rawName.isEmpty() ? skillDir.getFileName().toString() : rawName;
            if (!safeName(skillName)) {
                return new Result(item.id(), "", false, "invalid_package: unsafe skill name " + skillName);
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("version", firstText(text(meta.get("version")), item.versionId()));
            details.put("author", firstText(item.author(), authorOf(meta)));
            if (!item.sha256().isEmpty()) {
                details.put("verification", Map.of("checksum_sha256", item.sha256().toLowerCase(Locale.ROOT)));
            }
            return place(item, skillDir, skillName, details, referenced);
        } finally {
            deleteTree(staging);
        }
    }

    /**
     * The record of the row's own installation; a skill the user installed under the same id is not one.
     *
     * @param item the row whose installation is looked up
     * @return the ledger record of the prebuilt skill with the id of the row, empty when there is none
     */
    private Optional<Map<String, Object>> recorded(Item item) {
        return state.records().stream().filter(record -> PREBUILT.equals(text(record.get("source_type")))
                && item.id().equals(text(record.get("skill_id")))).findFirst();
    }

    /**
     * Puts an unpacked skill in the place of the installed one and records it. The staging directory lies on the same
     * file system, so the skill appears in one step, and the previous version returns when the record cannot be
     * written.
     *
     * @param item the row the skill belongs to
     * @param skillDir the unpacked skill inside the staging directory
     * @param skillName the name of the skill, also of its directory
     * @param details the values that describe the package, for the ledger record
     * @param referenced the ids of the skills the template still references
     * @return the outcome; a failure when a skill that must stay has the same name
     * @throws IOException when the name is unsafe, or the skill cannot be moved or recorded
     */
    private Result place(Item item, Path skillDir, String skillName, Map<String, Object> details,
            Set<String> referenced) throws IOException {
        Path destination = state.directoryOf(Map.of("name", skillName))
                .orElseThrow(() -> new IOException("invalid_package: unsafe skill name " + skillName));
        ReentrantLock lock = SkillDirectoryLocks.of(skillsDir);
        lock.lock();
        try {
            Optional<Map<String, Object>> occupant = state.records().stream()
                    .filter(record -> skillName.equals(text(record.get("name")))
                            || state.directoryOf(record).filter(destination::equals).isPresent()).findFirst();
            if (occupant.isPresent() ? !isReplaceable(occupant.get(), item, referenced)
                    : Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                return new Result(item.id(), skillName, false, "skill_name_conflict: " + skillName);
            }
            Optional<Map<String, Object>> known = recorded(item);
            swap(skillDir, destination,
                    record(item, skillName, known.or(() -> occupant).orElse(Map.of()), details));
            known.ifPresent(previous -> removeRenamed(previous, skillName, destination));
            return new Result(item.id(), skillName, true, null);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Only a prebuilt skill gives way: an older version of the row's own, or one no row names any more.
     *
     * @param record the ledger record of the skill that occupies the place
     * @param item the row that needs the place
     * @param referenced the ids of the skills the template still references
     * @return whether the skill of the record may be replaced by that of the row
     */
    private static boolean isReplaceable(Map<String, Object> record, Item item, Set<String> referenced) {
        String skillId = text(record.get("skill_id"));
        return PREBUILT.equals(text(record.get("source_type")))
                && (skillId.equals(item.id()) || !referenced.contains(skillId));
    }

    private void swap(Path skillDir, Path destination, Map<String, Object> record) throws IOException {
        Path backup = Files.createTempDirectory(skillsDir, STAGING_PREFIX);
        Path previous = backup.resolve("previous");
        try {
            if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(destination, previous);
            }
            boolean isPlaced = false;
            try {
                Files.move(skillDir, destination);
                isPlaced = true;
                state.put(record);
            } catch (IOException | RuntimeException error) {
                // Without the own move, what lies there now belongs to somebody else.
                if (isPlaced) {
                    deleteTree(destination);
                }
                if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)
                        && !Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(previous, destination);
                }
                throw error;
            }
        } finally {
            deleteTree(backup);
        }
    }

    /**
     * When the new version declares another name, the directory and the record of the old name are left over.
     *
     * @param previous the ledger record of the installation before this one
     * @param skillName the name the new version declares
     * @param destination the directory of the new version, which is never deleted here
     */
    private void removeRenamed(Map<String, Object> previous, String skillName, Path destination) {
        state.directoryOf(previous).filter(directory -> !directory.equals(destination))
                .ifPresent(PrebuiltSkillInstaller::deleteTree);
        String previousName = text(previous.get("name"));
        if (!previousName.equals(skillName)) {
            state.remove(previousName);
        }
    }

    /**
     * A recorded skill stays when its origin, checksum and version still match the row.
     *
     * @param record the ledger record of the installed skill
     * @param item the row that asks for the skill
     * @return whether the installed skill serves the row without another download
     */
    private boolean reusable(Map<String, Object> record, Item item) {
        if (state.directoryOf(record).filter(path -> Files.isRegularFile(path.resolve("SKILL.md"))).isEmpty()) {
            return false;
        }
        if (!item.origin().equals(text(record.get("origin")))) {
            return false;
        }
        if (!item.versionId().isEmpty() && !item.versionId().equals(text(record.get("version_id")))) {
            return false;
        }
        // The checksum of a row belongs to its address; a source checks its packages itself.
        if (!item.namesSource() && !item.sha256().isEmpty()) {
            Object verification = record.get("verification");
            String recorded = verification instanceof Map<?, ?> values
                    ? text(values.get("checksum_sha256")).toLowerCase(Locale.ROOT) : "";
            if (!item.sha256().toLowerCase(Locale.ROOT).equals(recorded)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Builds the record Python's {@code record_skill_installation} writes; identity and first date stay.
     *
     * @param item the row the skill was installed for
     * @param skillName the name of the skill, also of its directory
     * @param previous the ledger record to continue, empty for a first installation
     * @param details the values that describe the package, such as version and author; empty ones are left out
     * @return the ledger record to store
     */
    private static Map<String, Object> record(Item item, String skillName, Map<String, Object> previous,
            Map<String, Object> details) {
        String now = Instant.now().toString();
        Map<String, Object> record = new LinkedHashMap<>(previous);
        record.put("installation_id",
                firstText(text(previous.get("installation_id")), UUID.randomUUID().toString()));
        record.put("name", skillName);
        record.put("declared_name", skillName);
        record.put("entity_dir", skillName);
        record.put("source_type", PREBUILT);
        record.put("source", item.sourceId().isEmpty() ? "enterprise-prebuilt" : item.sourceId());
        record.put("origin", item.origin());
        record.put("installed_at", firstText(text(previous.get("installed_at")), now));
        record.put("updated_at", now);
        record.putIfAbsent("enabled", true);
        record.put("skill_id", item.id());
        putOrRemove(record, "source_id", item.sourceId());
        putOrRemove(record, "version_id", item.versionId());
        // Left over from another version or another way of installation, these would describe the wrong package.
        record.keySet().removeAll(List.of("fingerprint", "verification"));
        details.forEach((key, value) -> {
            if (value != null && !"".equals(value)) {
                record.put(key, value);
            }
        });
        record.putIfAbsent("version", "");
        return record;
    }

    private static void putOrRemove(Map<String, Object> record, String key, String value) {
        if (value.isEmpty()) {
            record.remove(key);
        } else {
            record.put(key, value);
        }
    }

    private static String authorOf(Map<String, Object> meta) {
        return firstText(text(meta.get("author")), text(meta.get("publisher_name")),
                text(meta.get("owner_display_name")));
    }

    private static String firstText(String... values) {
        return Stream.of(values).map(PrebuiltSkillInstaller::text).filter(text -> !text.isEmpty()).findFirst()
                .orElse("");
    }

    /**
     * Removes the prebuilt skills of the workspace that the template no longer references.
     *
     * @param referenced the ids of the skills the template still references
     */
    private void removeStale(Set<String> referenced) {
        ReentrantLock lock;
        try {
            lock = SkillDirectoryLocks.of(skillsDir);
        } catch (IOException error) {
            LOG.warn("[skill_prebuilt] stale skills are not removed, the skills directory is gone", error);
            return;
        }
        lock.lock();
        try {
            for (Map<String, Object> record : state.records()) {
                String skillId = text(record.get("skill_id"));
                if (!PREBUILT.equals(text(record.get("source_type"))) || skillId.isEmpty()
                        || referenced.contains(skillId)) {
                    continue;
                }
                Optional<Path> directory = state.directoryOf(record);
                directory.ifPresent(PrebuiltSkillInstaller::deleteTree);
                state.remove(text(record.get("name")));
                LOG.info("[skill_prebuilt] removed skill no longer referenced: id={} is_directory_valid={}", skillId,
                        directory.isPresent());
            }
        } finally {
            lock.unlock();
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
            return walk.filter(path -> "SKILL.md".equals(path.getFileName().toString()))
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
        return !name.isEmpty() && !".".equals(name) && !"..".equals(name) && name.length() <= 128
                && name.matches("[A-Za-z0-9._-]+");
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static void deleteTree(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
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

    private record Item(String id, String packageUrl, String sourceId, String versionId, String sha256,
            String author) {
        boolean namesSource() {
            return !sourceId.isEmpty() && !versionId.isEmpty();
        }

        String origin() {
            return namesSource() ? sourceId + ":" + id : packageUrl;
        }
    }

    private static Item item(Map<String, Object> row) {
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
        String packageUrl = text(row.get("package_url"));
        return new Item(id, packageUrl, sourceId, versionId, sha, text(data.get("author")));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
