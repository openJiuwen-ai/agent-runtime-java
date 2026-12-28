/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One skill of a hub's catalogue.
 *
 * @param skillId identifier of the skill
 * @param versionId identifier of its latest version
 * @param name name of the skill
 * @param displayName name the user sees
 * @param shortDescription description, empty when unknown
 * @param version latest version as the user reads it, empty when unknown
 * @param tags labels
 * @param allVersions identifiers of all versions
 * @param metadata further fields of the hub; credentials are not among them
 * @since 2026-12-28
 */
record SkillCandidate(String skillId, String versionId, String name, String displayName, String shortDescription,
        String version, List<String> tags, List<String> allVersions, Map<String, Object> metadata) {
    /** Metadata the WebUI reads from the card itself. */
    private static final List<String> LIFTED = List.of("namespace", "slug", "canonical_slug", "owner_display_name",
            "homepage", "rating_avg", "rating_count", "download_count", "updated_at", "previous_version",
            "fingerprint", "accessible", "asset_type");

    /**
     * Reads one entry of the catalogue.
     *
     * @param raw entry as the hub sent it
     * @return the candidate
     * @throws SourceFailure when a mandatory field is missing
     */
    static SkillCandidate of(Map<?, ?> raw) {
        String skillId = HubValues.firstText(raw, "asset_id", "skill_id", "id");
        String versionId = HubValues.firstText(raw, "latest_version_id", "version_id", "latest_version");
        String name = HubValues.firstText(raw, "name");
        if (name.isEmpty()) {
            name = skillId;
        }
        if (skillId.isEmpty() || versionId.isEmpty()) {
            throw new SourceFailure("source_response_invalid", "SwarmSkillHub item 缺少 asset_id/latest_version/name");
        }
        String displayName = HubValues.firstText(raw, "display_name");
        return new SkillCandidate(skillId, versionId, name, displayName.isEmpty() ? name : displayName,
                HubValues.firstText(raw, "short_desc", "summary", "description"),
                HubValues.firstText(raw, "latest_version", "version"),
                texts(HubValues.either(raw, "labels", "tags"), "name", "label"),
                texts(raw.get("versions"), "version_id", "version"), metadataOf(raw));
    }

    /**
     * Reads a list whose items are texts or objects that hold the text under one of the keys.
     *
     * @param value the list as the hub sent it; anything else counts as an empty list
     * @param keys the keys that may hold the text of an object, in order of preference
     * @return the texts that are not empty, in the order of the list
     */
    private static List<String> texts(Object value, String... keys) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> items) {
            for (Object item : items) {
                String text = item instanceof Map<?, ?> fields ? HubValues.firstText(fields, keys)
                        : HubValues.text(item);
                if (!text.isEmpty()) {
                    result.add(text);
                }
            }
        }
        return result;
    }

    private static Map<String, Object> metadataOf(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("fingerprint", raw.get("fingerprint"));
        result.put("namespace", HubValues.firstText(raw, "namespace", "space_name"));
        result.put("slug", raw.get("slug"));
        result.put("canonical_slug", raw.get("canonical_slug"));
        result.put("owner_display_name", HubValues.firstText(raw, "publisher_name", "author"));
        result.put("homepage", HubValues.firstText(raw, "homepage", "detail_url"));
        result.put("rating_avg", HubValues.either(raw, "rating_avg", "rating"));
        result.put("rating_count", raw.get("rating_count"));
        result.put("download_count", HubValues.either(raw, "download_count", "install_count"));
        result.put("updated_at", HubValues.either(raw, "updated_at", "update_time"));
        result.put("previous_version", raw.get("previous_version"));
        result.put("accessible", raw.get("accessible"));
        result.put("downloadable", raw.get("downloadable"));
        result.put("asset_type", raw.get("asset_type"));
        result.values().removeIf(value -> value == null || "".equals(value));
        return result;
    }

    /**
     * Renders the entry of {@code skills.source.search}. Empty lists and unknown values are left out, except the tags.
     *
     * @param sourceId source the candidate comes from
     * @return the card
     */
    Map<String, Object> card(String sourceId) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("source_id", sourceId);
        card.put("skill_id", skillId);
        card.put("version_id", versionId);
        card.put("name", name);
        card.put("display_name", displayName);
        if (!shortDescription.isEmpty()) {
            card.put("short_description", shortDescription);
        }
        if (!version.isEmpty()) {
            card.put("version", version);
        }
        card.put("icon_uri", "");
        card.put("tags", tags);
        card.put("category_name", "");
        if (!allVersions.isEmpty()) {
            card.put("all_versions", allVersions);
        }
        if (!metadata.isEmpty()) {
            card.put("metadata", metadata);
        }
        LIFTED.stream().filter(metadata::containsKey).forEach(key -> card.put(key, metadata.get(key)));
        return card;
    }
}
