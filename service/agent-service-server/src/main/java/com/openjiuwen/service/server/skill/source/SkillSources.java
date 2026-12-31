/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The skill sources of one request.
 *
 * <p>An invalid entry only makes its own source unusable. The Python kernel then drops the whole configuration, which
 * hides the valid sources of the same agent, too.
 *
 * @since 2026-12-28
 */
final class SkillSources {
    private static final Logger log = LoggerFactory.getLogger(SkillSources.class);
    private static final String KIND = "skill";

    private final Map<String, SkillSource> sources = new LinkedHashMap<>();
    private final Map<String, SourceFailure> rejected = new HashMap<>();

    private SkillSources() {
    }

    /**
     * Reads the sources an administrator configured.
     *
     * @param rows rows of the slot {@code source_config}, those of connectors included
     * @param environment environment lookup
     * @return the sources
     */
    static SkillSources of(List<Map<String, Object>> rows, Function<String, String> environment) {
        SkillSources result = new SkillSources();
        for (Map<String, Object> row : rows) {
            boolean isEnabled = !row.containsKey("enabled") || HubValues.isTruthy(row.get("enabled"));
            if (isEnabled && KIND.equalsIgnoreCase(HubValues.text(row.get("kind")))
                    && row.get("source_entry") instanceof Map<?, ?> entry) {
                result.add(entry, environment);
            }
        }
        return result;
    }

    /**
     * Adds the source of the public hub unless an entry has its name.
     *
     * @return this object
     */
    SkillSources withPublicHub() {
        SkillSource hub = SkillSource.ofPublicHub();
        if (!rejected.containsKey(hub.id())) {
            sources.putIfAbsent(hub.id(), hub);
        }
        return this;
    }

    private void add(Map<?, ?> entry, Function<String, String> environment) {
        String id = HubValues.text(entry.get("source_id"));
        try {
            SkillSource source = SkillSource.parse(entry, environment);
            if (sources.putIfAbsent(id, source) != null) {
                log.warn("Skill source ignored, source_id={} reason=duplicate source_id", id);
            }
        } catch (SourceFailure failure) {
            log.warn("Skill source rejected, source_id={} reason={}", id, failure.getMessage());
            rejected.putIfAbsent(id, failure);
        }
    }

    /**
     * Describes the sources, the one with the highest priority first.
     *
     * @return the entries of {@code skills.source.providers}
     */
    List<Map<String, Object>> describe() {
        return sources.values().stream()
                .sorted(Comparator.comparingLong(SkillSource::priority).reversed().thenComparing(SkillSource::id))
                .map(SkillSource::describe).toList();
    }

    /**
     * Finds a source for one use.
     *
     * @param id identifier of the source
     * @param capability what the caller is going to do with it
     * @return the source
     * @throws SourceFailure when it is unknown, disabled, misconfigured or not meant for this use
     */
    SkillSource require(String id, String capability) {
        SkillSource source = sources.get(id);
        if (source == null) {
            SourceFailure reason = rejected.get(id);
            throw reason != null ? reason
                    : new SourceFailure("source_not_found", "skill source not found: " + id);
        }
        if (!source.isEnabled()) {
            throw new SourceFailure("source_disabled", "skill source is disabled: " + id);
        }
        if (!source.capabilities().contains(capability)) {
            throw new SourceFailure("source_capability_unsupported",
                    "skill source " + id + " does not support " + capability);
        }
        return source;
    }
}
