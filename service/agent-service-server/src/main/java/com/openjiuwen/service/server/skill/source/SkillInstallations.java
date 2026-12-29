/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import com.openjiuwen.service.server.skill.SkillStore;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The records of skills installed from a source, in the form the Python kernel shares with this server.
 *
 * @since 2026-12-28
 */
final class SkillInstallations {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSxxx");
    private static final String NAME = "name";
    private static final String ENTITY_DIR = "entity_dir";
    private static final String DISPLAY_NAME = "display_name";
    private static final String MARKET_NAME = "market_display_name";

    /** What the answer of an installation tells; paths and times are not among it. */
    private static final List<String> ANSWERED = List.of("installation_id", NAME, "declared_name", "source_type",
            "source_id", "skill_id", "version_id", "version", "enabled", "installed", "removable", "consistency",
            "author", MARKET_NAME, DISPLAY_NAME);

    private SkillInstallations() {
    }

    /**
     * Returns the time as Python writes it.
     *
     * @return the current time in UTC
     */
    static String now() {
        return OffsetDateTime.now(ZoneOffset.UTC).format(TIME);
    }

    /**
     * Finds the installation of a skill of a source.
     *
     * @param records installation records
     * @param sourceId the source
     * @param skillId identifier of the skill in the source
     * @return its record
     */
    static Optional<Map<String, Object>> find(List<Map<String, Object>> records, String sourceId, String skillId) {
        return records.stream().filter(record -> HubValues.text(record.get("source_id")).equals(sourceId)
                && HubValues.text(record.get("skill_id")).equals(skillId)).findFirst();
    }

    /**
     * Returns the directory name of an installed skill.
     *
     * @param record its record
     * @return the name, empty for an empty record
     */
    static String directoryOf(Map<String, Object> record) {
        return HubValues.firstText(record, ENTITY_DIR, NAME);
    }

    /**
     * Builds the record of an installation. Keys of the previous record that are not in the result stay.
     *
     * @param previous record of the installation that is replaced, empty for a new one
     * @param name name of the skill
     * @param request what was asked for
     * @param download the package
     * @param version version the user reads
     * @return the keys to write
     */
    static Map<String, Object> record(Map<String, Object> previous, String name, InstallRequest request,
            SkillHub.Download download, String version) {
        String now = now();
        String directory = directoryOf(previous);
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("installation_id", orElse(previous, "installation_id", UUID.randomUUID().toString()));
        record.put(NAME, name);
        record.put("declared_name", name);
        record.put(ENTITY_DIR, directory.isEmpty() ? name : directory);
        record.put("source_type", "user");
        record.put("source", request.sourceId());
        record.put("origin", request.sourceId() + ":" + request.skillId());
        record.put("version", version);
        record.put("installed_at", orElse(previous, "installed_at", now));
        record.put("updated_at", now);
        record.put("enabled", !previous.containsKey("enabled") || HubValues.isTruthy(previous.get("enabled")));
        record.put("source_id", request.sourceId());
        record.put("skill_id", request.skillId());
        record.put("version_id", request.versionId());
        String author = download.artifact().author().isEmpty() ? request.author() : download.artifact().author();
        putIfGiven(record, "fingerprint", download.artifact().fingerprint());
        putIfGiven(record, MARKET_NAME, request.displayName());
        putIfGiven(record, "author", limited(author, 200));
        putDisplayName(record, previous, name);
        if (download.verification() != null) {
            record.put("verification", download.verification());
        }
        return record;
    }

    /**
     * The market title becomes the displayed name unless another market gave the skill a name of its own.
     *
     * @param record the new installation record, which receives the displayed name
     * @param previous the record of the installation that is replaced, empty for a new one
     * @param name the name of the skill
     */
    private static void putDisplayName(Map<String, Object> record, Map<String, Object> previous, String name) {
        String previousTitle = HubValues.text(previous.get(MARKET_NAME));
        String title = record.containsKey(MARKET_NAME) ? HubValues.text(record.get(MARKET_NAME)) : previousTitle;
        String shown = HubValues.text(previous.get(DISPLAY_NAME));
        if (!title.isEmpty() && (shown.isEmpty() || shown.equals(name) || shown.equals(previousTitle))) {
            record.put(DISPLAY_NAME, title);
        }
    }

    private static String orElse(Map<String, Object> values, String key, String fallback) {
        String text = HubValues.text(values.get(key));
        return text.isEmpty() ? fallback : text;
    }

    private static void putIfGiven(Map<String, Object> record, String key, String value) {
        if (!value.isEmpty()) {
            record.put(key, value);
        }
    }

    /**
     * Shortens a text of a request or a hub.
     *
     * @param text the text
     * @param length most characters
     * @return the text, cut off when it is longer
     */
    static String limited(String text, int length) {
        return text.codePointCount(0, text.length()) <= length ? text
                : text.substring(0, text.offsetByCodePoints(0, length));
    }

    /**
     * Describes an installation completely.
     *
     * @param record its record
     * @param store the skills of the user
     * @return the record with its state on disk
     */
    static Map<String, Object> describe(Map<String, Object> record, SkillStore store) {
        String directory = directoryOf(record);
        boolean isReady = store.names().contains(directory);
        String type = HubValues.text(record.get("source_type"));
        Map<String, Object> result = new LinkedHashMap<>(record);
        result.put("installed", isReady);
        result.put("enabled", !store.disabledNames().contains(directory));
        result.put("removable", type.isEmpty() || "user".equals(type));
        result.put("consistency", isReady ? "ok" : "inconsistent");
        if ("prebuilt".equals(type)) {
            result.put("sync_status", isReady ? "synced" : "failed");
        }
        return result;
    }

    /**
     * Describes a new installation the way {@code skills.source.install} answers.
     *
     * @param record its record
     * @param store the skills of the user
     * @return the keys the user may see that have a value
     */
    static Map<String, Object> summary(Map<String, Object> record, SkillStore store) {
        Map<String, Object> complete = describe(record, store);
        Map<String, Object> result = new LinkedHashMap<>();
        ANSWERED.stream().filter(key -> complete.get(key) != null).forEach(key -> result.put(key, complete.get(key)));
        return result;
    }
}
