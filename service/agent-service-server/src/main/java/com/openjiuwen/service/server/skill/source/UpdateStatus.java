/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.source;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Compares an installed skill with the catalogue of its source.
 *
 * @since 2026-12-28
 */
final class UpdateStatus {

    /** Code of a check the hub did not answer. */
    static final String CODE_FAILED = "update_check_failed";

    private static final String REMOTE_STATUS = "remote_status";
    private static final String HAS_UPDATE = "has_update";
    private static final String ACCESSIBLE = "accessible";
    private static final String CHECKED_AT = "checked_at";
    private static final String AVAILABLE = "available";

    private UpdateStatus() {
    }

    /**
     * Compares one skill.
     *
     * @param record its installation record
     * @param candidate the skill in the catalogue, empty when it is not offered any more
     * @param checkedAt time of the check
     * @return the entry of {@code skills.updates.check}
     */
    static Map<String, Object> of(Map<String, Object> record, Optional<SkillCandidate> candidate, String checkedAt) {
        Map<String, Object> result = identity(record);
        result.put("current_version", record.get("version"));
        if (candidate.isEmpty()) {
            result.put(HAS_UPDATE, false);
            result.put(ACCESSIBLE, false);
            result.put(REMOTE_STATUS, "removed");
        } else {
            compare(result, record, candidate.get());
        }
        result.put(CHECKED_AT, checkedAt);
        result.values().removeIf(Objects::isNull);
        return result;
    }

    private static void compare(Map<String, Object> result, Map<String, Object> record, SkillCandidate candidate) {
        Object accessible = candidate.metadata().get(ACCESSIBLE);
        String status;
        if (!HubValues.flag(accessible, true)) {
            status = "no_access";
        } else if (!HubValues.flag(candidate.metadata().get("downloadable"), true)) {
            status = "not_downloadable";
        } else {
            status = AVAILABLE;
        }
        String installed = HubValues.text(record.get("fingerprint"));
        String offered = HubValues.text(candidate.metadata().get("fingerprint"));
        boolean isComparable = !installed.isEmpty() && !offered.isEmpty();
        boolean isSameContent = isComparable && installed.equals(offered);
        result.put("latest_version_id", candidate.versionId());
        result.put("latest_version", candidate.version().isEmpty() ? null : candidate.version());
        result.put(HAS_UPDATE, AVAILABLE.equals(status) && !isSameContent
                && !candidate.versionId().equals(HubValues.text(record.get("version_id"))));
        result.put("fingerprint_matched", isComparable ? isSameContent : null);
        result.put(ACCESSIBLE, accessible == null ? null : HubValues.flag(accessible, true));
        result.put(REMOTE_STATUS, status);
    }

    /**
     * Reports skills whose source could not be asked.
     *
     * @param records their installation records
     * @param code why the source could not be asked
     * @param checkedAt time of the check
     * @return the entries of {@code skills.updates.check}
     */
    static List<Map<String, Object>> unknown(List<Map<String, Object>> records, String code, String checkedAt) {
        return records.stream().map(record -> {
            Map<String, Object> result = identity(record);
            result.put(HAS_UPDATE, false);
            result.put(REMOTE_STATUS, "unknown");
            result.put("error_code", code);
            result.put(CHECKED_AT, checkedAt);
            return result;
        }).toList();
    }

    private static Map<String, Object> identity(Map<String, Object> record) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("installation_id", record.get("installation_id"));
        result.put("name", record.get("name"));
        result.put("source_id", record.get("source_id"));
        result.put("skill_id", record.get("skill_id"));
        result.put("current_version_id", record.get("version_id"));
        return result;
    }
}
