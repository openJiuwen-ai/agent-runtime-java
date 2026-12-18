/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.skillupload;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.runtime.foundation.db.JsonColumnCodec;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/skill_upload/service.py (module-level constants and helpers).
 *
 * <p>The stateful part of the module is {@link SkillUploadService}. Rows are {@code Map<String, Object>} as
 * returned by {@link com.openjiuwen.runtime.foundation.db.DbHandler}.
 *
 * @since 2026-12-18
 */
public final class Service {
    /** Python {@code _ORDER_TABLE}. */
    static final String ORDER_TABLE = "approval_order";

    /** Python {@code _SCAN_CHUNK}: block size used to scan an applicant's orders. */
    static final int SCAN_CHUNK = 100;

    /** Python {@code _SCOPES}. */
    static final Set<String> SCOPES = Set.of("active", "history", "all");

    /** Python {@code _VALID_STATUSES}. */
    static final Set<String> VALID_STATUSES = Set.of("pending", "approved", "rejected", "expired");

    private Service() {
    }

    /**
     * Python {@code _g}: dict lookup with default.
     *
     * @param row row
     * @param key key
     * @return value or {@code null}
     */
    static Object g(Map<String, Object> row, String key) {
        return row == null ? null : row.get(key);
    }

    /**
     * Python {@code str(value or "")}.
     *
     * @param value value
     * @return text, empty for falsy values
     */
    static String text(Object value) {
        return Approval.pyStrOrEmpty(value);
    }

    /**
     * Python {@code approval.service._json_value(value, default)}: JSON text is parsed; text that is not JSON is
     * returned unchanged.
     *
     * @param value raw column value
     * @param defaultValue default for {@code null}
     * @return parsed value
     */
    static Object jsonValue(Object value, Object defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof String) {
            try {
                return JsonColumnCodec.mapper().readValue((String) value, Object.class);
            } catch (JsonProcessingException exc) {
                // JSON columns may legitimately contain a scalar string.
                return value;
            }
        }
        return value;
    }

    /**
     * Narrows a value to a dict (Python {@code isinstance(x, dict)}).
     *
     * @param value value
     * @return the dict, or empty when the value is not a dict
     */
    @SuppressWarnings("unchecked")
    static Optional<Map<String, Object>> asDict(Object value) {
        if (value instanceof Map) {
            return Optional.of((Map<String, Object>) value);
        }
        return Optional.empty();
    }

    /**
     * Python {@code _order_expired}: an empty {@code expires_at} means "never expires" (legacy orders); an
     * unparsable value is treated as not expired.
     *
     * @param value expires_at as datetime or text
     * @param now current time
     * @return whether the order expired
     */
    static boolean orderExpired(Object value, Instant now) {
        Optional<Instant> parsed = Retention.parseTime(value);
        return parsed.isPresent() && !parsed.get().isAfter(now);
    }

    /**
     * Python {@code _matches_scope}.
     *
     * @param row order row
     * @param scope active, history or all
     * @return whether the row belongs to the scope
     */
    static boolean matchesScope(Map<String, Object> row, String scope) {
        if ("all".equals(scope)) {
            return true;
        }
        String status = text(g(row, "status"));
        String installStatus = asDict(jsonValue(g(row, "result_data"), new LinkedHashMap<String, Object>()))
            .map(result -> text(result.get("install_status")))
            .orElse("");
        if ("active".equals(scope)) {
            return "pending".equals(status) || ("approved".equals(status) && !"installed".equals(installStatus));
        }
        // history: rejected, expired or installed
        return "rejected".equals(status) || "expired".equals(status) || "installed".equals(installStatus);
    }

    /**
     * Python {@code _matches_list_filters}.
     *
     * @param row order row
     * @param status status filter or {@code null}
     * @param scope scope
     * @return whether the row passes both filters
     */
    static boolean matchesListFilters(Map<String, Object> row, String status, String scope) {
        if (status != null && !text(g(row, "status")).equals(status)) {
            return false;
        }
        return matchesScope(row, scope);
    }

    /**
     * Python {@code _item_out}: list item of "my uploads".
     *
     * @param row order row
     * @param rejectComment latest reject comment
     * @return item dict
     */
    static Map<String, Object> itemOut(Map<String, Object> row, String rejectComment) {
        Map<String, Object> applyData = asDict(jsonValue(g(row, "apply_data"), new LinkedHashMap<String, Object>()))
            .orElseGet(LinkedHashMap::new);
        Optional<Map<String, Object>> resultData =
            asDict(jsonValue(g(row, "result_data"), new LinkedHashMap<String, Object>()));
        String installStatus = resultData.map(result -> text(result.get("install_status"))).orElse("");
        String expiresAtText = Utils.isoDatetime(g(row, "expires_at"));
        String installDetail = resultData.map(result -> text(result.get("detail")).strip())
            .filter(detail -> !detail.isEmpty())
            .orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("order_num", g(row, "order_num"));
        out.put("upload_id", applyData.get("upload_id"));
        out.put("skill_name", applyData.get("skill_name"));
        out.put("skill_version", applyData.get("skill_version"));
        out.put("approver_id", g(row, "approver_id"));
        out.put("status", g(row, "status"));
        out.put("install_status", installStatus.isEmpty() ? null : installStatus);
        out.put("install_detail", installDetail);
        out.put("replace", Approval.truthy(applyData.get("replace")));
        Object reason = g(row, "reason");
        out.put("reason", Approval.truthy(reason) ? reason : "");
        out.put("package_expires_at", expiresAtText);
        out.put("latest_reject_comment", rejectComment);
        out.put("created_at", Utils.isoDatetime(g(row, "created_at")));
        out.put("updated_at", Utils.isoDatetime(g(row, "updated_at")));
        return out;
    }
}
