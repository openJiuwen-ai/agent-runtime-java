/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.infrastructure.logmasking.CompiledMaskingRule;
import com.openjiuwen.manager.server.infrastructure.logmasking.Engine;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApplicationConfigModels;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleOut;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/log_masking_rule.py.
 *
 * <p>Log masking rules: Manager DB plus Gateway HTTP push. This class holds the module-level functions
 * ({@code seed_builtin_log_masking_rules}, {@code push_log_masking_rules_sync_to_gateway}) and helpers; the
 * service class is {@link LogMaskingRuleService}.
 *
 * @since 2026-12-18
 */
@Component
public class LogMaskingRule {
    /** Python {@code _REST_LOG_MASKING_SOURCE}: source of rules created through the REST API. */
    static final String REST_LOG_MASKING_SOURCE = "custom";

    /** Python {@code _TABLE}. */
    static final String TABLE = ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF.tableName();

    /** Python {@code _LIST_ALL_CAP}. */
    static final int LIST_ALL_CAP = 10_000;

    /** Gateway path of the log masking rules collection. */
    static final String GATEWAY_PATH = "/api/v1/log-masking-rules";

    /** Python {@code _GATEWAY_PUSH_DROP_KEYS}. */
    static final Set<String> GATEWAY_PUSH_DROP_KEYS = Set.of("id", "created_at", "updated_at", "cluster_id");

    /** Python {@code _ALLOWED_SORT_FIELDS}. */
    static final Set<String> ALLOWED_SORT_FIELDS =
            Set.of("rule_name", "description", "pattern", "replacement", "priority", "updated_at");

    /** Python {@code _DEFAULT_LOG_MASKING_ORDER_BY}: (field, is_desc) pairs. */
    static final List<Map.Entry<String, Boolean>> DEFAULT_LOG_MASKING_ORDER_BY =
            List.of(Map.entry("priority", false), Map.entry("updated_at", true));

    private static final String[] SEARCH_FIELDS = {
        "rule_id", "rule_name", "description", "pattern", "replacement", "priority", "source",
    };

    private final Client client;
    private final Clock clock;

    /**
     * Creates the module bean.
     *
     * @param client Manager to Gateway config push client ({@code gateway_request})
     * @param clock clock provider (defaults to {@link Clock#systemUTC()} when no bean exists)
     */
    public LogMaskingRule(Client client, ObjectProvider<Clock> clock) {
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Writes the built-in {@code log_masking_rule} seed rows of an instance (Manager DB only, no Gateway push).
     * Rules whose {@code rule_id} already exists are skipped. Python {@code seed_builtin_log_masking_rules}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return number of rows created (0 for a blank {@code clusterId})
     */
    public int seedBuiltinLogMaskingRules(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            return 0;
        }
        List<Map<String, Object>> existingRows = handler.listRecords(TABLE, Map.of("cluster_id", jid));
        Set<String> existingRuleIds = new HashSet<>();
        for (Map<String, Object> row : existingRows) {
            existingRuleIds.add(AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "rule_id", "")));
        }

        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        int created = 0;
        for (Map<String, Object> row : builtinSeedRows(jid)) {
            String ruleId = AppConfigRowValues.strOrEmpty(row.get("rule_id"));
            if (ruleId.isEmpty() || existingRuleIds.contains(ruleId)) {
                continue;
            }
            Map<String, Object> payload = new LinkedHashMap<>(row);
            Object replacement = row.get("replacement");
            payload.put("replacement",
                    PyCompat.truthy(replacement) ? PyCompat.str(replacement) : Engine.DEFAULT_REPLACEMENT);
            payload.put("created_at", now);
            payload.put("updated_at", now);
            if (handler.create(TABLE, payload) != null) {
                created++;
                existingRuleIds.add(ruleId);
            }
        }
        return created;
    }

    /**
     * After Gateway registration: bulk-pushes every rule of the instance from the Manager DB to the Gateway DB (the
     * Gateway upserts by {@code rule_id}). Python {@code push_log_masking_rules_sync_to_gateway}.
     *
     * @param handler DB handler
     * @param clusterId instance (cluster) id
     * @return the last gateway response, or {@code {"success_flag": true, "result": {"synced": 0},
     *     "transport": "http"}} when nothing was pushed
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushLogMaskingRulesSyncToGateway(DbHandler handler, String clusterId) {
        String jid = AppConfigRowValues.stripOrEmpty(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        List<Map<String, Object>> rows = handler.listRecords(TABLE, Map.of("cluster_id", jid));
        List<Map<String, Object>> rules = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            rules.add(rowToSyncPayload(row));
        }
        Map<String, Object> last = null;
        for (Map<String, Object> rule : rules) {
            last = client.gatewayRequest(jid, "POST", GATEWAY_PATH, cleanForGatewayPush(rule));
        }
        if (PyCompat.truthy(last)) {
            return last;
        }
        return AppConfigRowValues.syncResult(0);
    }

    /**
     * Python {@code _builtin_seed_rows}: one seed row per built-in compiled rule.
     *
     * @param clusterId instance (cluster) id
     * @return seed rows
     */
    static List<Map<String, Object>> builtinSeedRows(String clusterId) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (CompiledMaskingRule rule : Engine.compiledDefaultRules()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("cluster_id", clusterId);
            row.put("rule_id", rule.ruleId());
            row.put("rule_name", rule.name());
            row.put("description", "builtin seed: " + rule.ruleId());
            row.put("pattern", rule.pattern());
            row.put("replacement", rule.replacement());
            row.put("priority", rule.priority());
            row.put("with_fingerprint", rule.withFingerprint());
            row.put("source", "builtin");
            row.put("enabled", true);
            row.put("data", null);
            rows.add(row);
        }
        return rows;
    }

    /**
     * Python {@code _clean_for_gateway_push}: drops {@link #GATEWAY_PUSH_DROP_KEYS}.
     *
     * @param payload rule payload
     * @return a copy without the dropped keys
     */
    static Map<String, Object> cleanForGatewayPush(Map<String, Object> payload) {
        Map<String, Object> clean = new LinkedHashMap<>();
        payload.forEach((key, value) -> {
            if (!GATEWAY_PUSH_DROP_KEYS.contains(key)) {
                clean.put(key, value);
            }
        });
        return clean;
    }

    /**
     * Python {@code _matches_search}: case-insensitive substring match over the rule id, name, description,
     * pattern, replacement, priority and source.
     *
     * @param row DB row
     * @param query search text
     * @return true when the (stripped) query is empty or any field contains it
     */
    static boolean matchesSearch(Map<String, Object> row, String query) {
        String needle = query.strip().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) {
            return true;
        }
        for (String field : SEARCH_FIELDS) {
            String value = AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, field, ""));
            if (value.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code _row_to_out}.
     *
     * @param row DB row
     * @return the API model
     */
    @SuppressWarnings("unchecked")
    static LogMaskingRuleOut rowToOut(Map<String, Object> row) {
        Object replacement = AppConfigRowValues.attr(row, "replacement", "");
        Object data = AppConfigRowValues.attr(row, "data", null);
        return new LogMaskingRuleOut(
                AppConfigRowValues.intOrZero(AppConfigRowValues.attr(row, "id", 0)),
                PyCompat.str(AppConfigRowValues.attr(row, "cluster_id", "")),
                PyCompat.str(AppConfigRowValues.attr(row, "rule_id", "")),
                PyCompat.str(AppConfigRowValues.attr(row, "rule_name", "")),
                stringOrNull(AppConfigRowValues.attr(row, "description", null)),
                PyCompat.str(AppConfigRowValues.attr(row, "pattern", "")),
                PyCompat.truthy(replacement) ? PyCompat.str(replacement) : Engine.DEFAULT_REPLACEMENT,
                AppConfigRowValues.intOrZero(AppConfigRowValues.attr(row, "priority", 0)),
                PyCompat.truthy(AppConfigRowValues.attr(row, "with_fingerprint", false)),
                PyCompat.str(AppConfigRowValues.attr(row, "source", "custom")),
                PyCompat.truthy(AppConfigRowValues.attr(row, "enabled", true)),
                data instanceof Map ? (Map<String, Object>) data : null,
                AppConfigRowValues.formatTsKeepOffset(AppConfigRowValues.attr(row, "created_at", null)).orElse(null),
                AppConfigRowValues.formatTsKeepOffset(AppConfigRowValues.attr(row, "updated_at", null)).orElse(null));
    }

    /**
     * Pydantic {@code LogMaskingRuleOut.model_dump(mode="json")}: field-ordered dictionary of the API model.
     *
     * @param out API model
     * @return the dictionary
     */
    static Map<String, Object> outToDict(LogMaskingRuleOut out) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", out.id());
        data.put("cluster_id", out.clusterId());
        data.put("rule_id", out.ruleId());
        data.put("rule_name", out.ruleName());
        data.put("description", out.description());
        data.put("pattern", out.pattern());
        data.put("replacement", out.replacement());
        data.put("priority", out.priority());
        data.put("with_fingerprint", out.withFingerprint());
        data.put("source", out.source());
        data.put("enabled", out.enabled());
        data.put("data", out.data());
        data.put("created_at", out.createdAt());
        data.put("updated_at", out.updatedAt());
        return data;
    }

    /**
     * Python {@code _row_to_sync_payload}: payload for the full sync, without {@code id} and timestamps (the Gateway
     * upserts by {@code rule_id}).
     *
     * @param row DB row
     * @return the sync payload
     */
    static Map<String, Object> rowToSyncPayload(Map<String, Object> row) {
        Map<String, Object> data = outToDict(rowToOut(row));
        data.remove("id");
        data.remove("created_at");
        data.remove("updated_at");
        return data;
    }

    private static String stringOrNull(Object value) {
        return value == null ? null : PyCompat.str(value);
    }
}
