/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateEditOut;
import com.openjiuwen.manager.server.schemas.A2AOutboundTemplateOut;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2a_outbound_template.py.
 *
 * <p>Module-level constants and pure helpers of the manager-owned outbound A2A Agent catalog CRUD; the service
 * itself is {@link A2AOutboundTemplateService}. {@code REFERENCE_SCAN_PAGE_SIZE} and {@code rowToUpdateSync} are
 * also used by {@code A2ADiscoverySettingsService.sync} (Python imports the private names from this module).
 *
 * @since 2026-12-18
 */
public final class A2aOutboundTemplate {
    /** Python {@code _TABLE}. */
    static final String TABLE = TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _POLICY_TABLE}. */
    static final String POLICY_TABLE = TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}. */
    static final int LIST_ALL_CAP = 10_000;

    /** Python {@code _REFERENCE_SCAN_PAGE_SIZE}. */
    public static final int REFERENCE_SCAN_PAGE_SIZE = 500;

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS = Set.of("template_name", "source_url", "enabled", "updated_at");

    /** Gateway template kind of this catalog. */
    static final String KIND = "a2a_outbound_templates";

    /** Mapper that validates row dicts into the output models (Python {@code Model(**payload)}). */
    private static final ObjectMapper OUT_MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private A2aOutboundTemplate() {
    }

    /**
     * Python {@code _registration_key}: {@code "sha256:" + sha256(source_url + "\n" + card_path)}.
     *
     * @param sourceUrl normalized source URL
     * @param cardPath normalized Agent Card path
     * @return registration key
     */
    static String registrationKey(String sourceUrl, String cardPath) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((sourceUrl + "\n" + cardPath).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is not available", exc);
        }
    }

    /**
     * Python {@code _row_payload}: the common projection of a catalog row.
     *
     * @param row database row
     * @return payload dict (snake_case keys)
     */
    static Map<String, Object> rowPayload(Map<String, Object> row) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", row.get("id"));
        payload.put("template_id", String.valueOf(row.get("template_id")));
        payload.put("template_name", row.get("template_name"));
        payload.put("description", row.get("description"));
        payload.put("source_url", row.get("source_url"));
        payload.put("card_path", row.get("card_path"));
        payload.put("agent_card", row.get("agent_card"));
        payload.put("card_fingerprint", row.get("card_fingerprint"));
        payload.put("card_revision", row.get("card_revision"));
        payload.put("selected_interface", row.get("selected_interface"));
        payload.put("credential_configured", truthy(row.get("credential")));
        payload.put("connect_timeout_seconds", row.get("connect_timeout_seconds"));
        payload.put("sync_wait_seconds", row.get("sync_wait_seconds"));
        payload.put("enabled", row.get("enabled"));
        payload.put("pending_revision", row.get("pending_revision"));
        payload.put("last_checked_at", Utils.isoDatetime(row.get("last_checked_at")));
        payload.put("last_error_code", row.get("last_error_code"));
        payload.put("last_error_summary", row.get("last_error_summary"));
        payload.put("data", row.get("data"));
        payload.put("created_at", Utils.isoDatetime(row.get("created_at")));
        payload.put("updated_at", Utils.isoDatetime(row.get("updated_at")));
        return payload;
    }

    /**
     * Python {@code row_to_out}.
     *
     * @param row database row
     * @param referenceCount effective reference count
     * @return output model
     */
    public static A2AOutboundTemplateOut rowToOut(Map<String, Object> row, int referenceCount) {
        Map<String, Object> payload = rowPayload(row);
        payload.put("reference_count", referenceCount);
        return OUT_MAPPER.convertValue(payload, A2AOutboundTemplateOut.class);
    }

    /**
     * Python {@code row_to_out} with the default {@code reference_count=0}.
     *
     * @param row database row
     * @return output model
     */
    public static A2AOutboundTemplateOut rowToOut(Map<String, Object> row) {
        return rowToOut(row, 0);
    }

    /**
     * Python {@code row_to_edit_out}: the output model including the stored credential.
     *
     * @param row database row
     * @param referenceCount effective reference count
     * @return edit output model
     */
    public static A2AOutboundTemplateEditOut rowToEditOut(Map<String, Object> row, int referenceCount) {
        Map<String, Object> payload = rowPayload(row);
        payload.put("reference_count", referenceCount);
        payload.put("credential", row.get("credential"));
        return OUT_MAPPER.convertValue(payload, A2AOutboundTemplateEditOut.class);
    }

    /**
     * Python {@code row_to_sync}: the payload pushed to gateways for a full sync.
     *
     * @param row database row
     * @return sync payload
     */
    public static Map<String, Object> rowToSync(Map<String, Object> row) {
        Map<String, Object> payload = rowPayload(row);
        for (String key : List.of("id", "created_at", "credential_configured", "pending_revision",
                "last_checked_at", "last_error_code", "last_error_summary")) {
            payload.remove(key);
        }
        Object rawCredential = row.get("credential");
        String credential = truthy(rawCredential) ? String.valueOf(rawCredential) : "";
        Map<String, Object> operation = new LinkedHashMap<>();
        if (!credential.isEmpty()) {
            operation.put("operation", "replace");
            operation.put("value", credential);
        } else {
            operation.put("operation", "clear");
        }
        payload.put("credential", operation);
        return payload;
    }

    /**
     * Python {@code _row_to_update_sync}: the PATCH payload pushed to referencing gateways.
     *
     * @param row database row
     * @param credentialOperation {@code keep}, {@code clear} or {@code replace}
     * @return update payload
     */
    public static Map<String, Object> rowToUpdateSync(Map<String, Object> row, String credentialOperation) {
        Map<String, Object> payload = rowToSync(row);
        payload.remove("template_id");
        if ("keep".equals(credentialOperation)) {
            payload.put("credential", Map.of("operation", "keep"));
        } else if ("clear".equals(credentialOperation)) {
            payload.put("credential", Map.of("operation", "clear"));
        }
        return payload;
    }

    /**
     * Python {@code _row_to_update_sync} with the default {@code credential_operation="keep"}.
     *
     * @param row database row
     * @return update payload
     */
    public static Map<String, Object> rowToUpdateSync(Map<String, Object> row) {
        return rowToUpdateSync(row, "keep");
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match on id, name, description and source URL.
     *
     * @param row database row
     * @param query search text
     * @return whether the row matches
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        Object description = row.get("description");
        List<Object> fields = new ArrayList<>();
        fields.add(row.get("template_id"));
        fields.add(row.get("template_name"));
        fields.add(truthy(description) ? description : "");
        fields.add(row.get("source_url"));
        for (Object value : fields) {
            if (String.valueOf(value).toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code _member_template_ids}: member ids of an access policy row (JSON list or JSON text).
     *
     * @param row access policy row
     * @return member template ids, empty when missing or malformed
     */
    static List<String> memberTemplateIds(Map<String, Object> row) {
        Object raw = row.get("member_template_ids");
        if (raw instanceof String text) {
            try {
                raw = OUT_MAPPER.readValue(text, Object.class);
            } catch (JsonProcessingException exc) {
                return List.of();
            }
        }
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object value : list) {
            out.add(String.valueOf(value));
        }
        return out;
    }

    /**
     * Python {@code model_dump(mode="json")} of an output model.
     *
     * @param model output model
     * @return JSON-shaped dict
     */
    static Map<String, Object> dump(Object model) {
        return OUT_MAPPER.convertValue(model, MAP_TYPE);
    }

    /**
     * Python truthiness of a database value.
     *
     * @param value value
     * @return {@code bool(value)}
     */
    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence s) {
            return !s.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        if (value instanceof java.util.Collection<?> c) {
            return !c.isEmpty();
        }
        return true;
    }

    /**
     * Python {@code (value or {})} for a JSON object column.
     *
     * @param value column value
     * @return the map or an empty map
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> mapOrEmpty(Object value) {
        if (value instanceof Map<?, ?> map && !map.isEmpty()) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    /**
     * Python equality of two values that may be numbers of different boxed types.
     *
     * @param left left value
     * @param right right value
     * @return whether the values are equal
     */
    static boolean pyEquals(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b) {
            return a.doubleValue() == b.doubleValue();
        }
        return Objects.equals(left, right);
    }
}
