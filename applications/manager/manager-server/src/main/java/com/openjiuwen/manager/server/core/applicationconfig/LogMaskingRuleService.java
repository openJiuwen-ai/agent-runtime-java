/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.logmasking.Engine;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleCreateBody;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleListQuery;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleOut;
import com.openjiuwen.manager.server.schemas.LogMaskingRuleUpdateBody;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * Port of manager_server/core/application_config/log_masking_rule.py ({@code LogMaskingRuleService}).
 *
 * <p>CRUD of log masking rules: every write is pushed to the Gateway first and only then applied to the Manager
 * DB. Within one cluster, enabled rules must have distinct priorities.
 *
 * @since 2026-12-18
 */
@Service
public class LogMaskingRuleService {
    private static final String TABLE = LogMaskingRule.TABLE;

    private final DbHandler handler;
    private final Client client;
    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param client Manager to Gateway config push client
     * @param clock clock provider (defaults to {@link Clock#systemUTC()} when no bean exists)
     */
    public LogMaskingRuleService(DbHandler handler, Client client, ObjectProvider<Clock> clock) {
        this.handler = handler;
        this.client = client;
        this.clock = clock.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Python {@code _assert_unique_enabled_priority}: within one cluster, the priority of an enabled rule must not
     * be used by another enabled rule.
     *
     * @param clusterId instance (cluster) id
     * @param priority candidate priority
     * @param enabled whether the candidate rule is enabled (nothing is checked otherwise)
     * @param excludeRuleId rule id to ignore (the rule being updated), or {@code null}
     * @throws IllegalArgumentException when the priority is already used
     */
    private void assertUniqueEnabledPriority(String clusterId, int priority, boolean enabled, String excludeRuleId) {
        if (!enabled) {
            return;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("enabled", true);
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, LogMaskingRule.LIST_ALL_CAP, 0);
        for (Map<String, Object> row : rows) {
            String rid = AppConfigRowValues.strOrEmpty(AppConfigRowValues.attr(row, "rule_id", ""));
            if (excludeRuleId != null && !excludeRuleId.isEmpty() && rid.equals(excludeRuleId)) {
                continue;
            }
            if (AppConfigRowValues.intOrZero(AppConfigRowValues.attr(row, "priority", 0)) == priority) {
                throw new IllegalArgumentException("priority already used by an enabled rule in this cluster");
            }
        }
    }

    /**
     * Creates a custom rule: validates it, pushes it to the Gateway, then writes the Manager DB.
     *
     * @param clusterId instance (cluster) id
     * @param body create body
     * @return the created rule
     * @throws IllegalArgumentException on validation errors, duplicate enabled priority, Gateway sync failure or
     *     DB write failure
     */
    public LogMaskingRuleOut create(String clusterId, LogMaskingRuleCreateBody body) {
        String jid = PyCompat.str(clusterId).strip();
        String ruleId = Engine.normalizeRuleId(UUID.randomUUID().toString());
        OffsetDateTime now = AppConfigRowValues.utcNow(clock);
        int priority = AppConfigRowValues.pyInt(body.priority());
        boolean enabled = PyCompat.truthy(body.enabled());
        Map<String, Object> createdPayload = new LinkedHashMap<>();
        createdPayload.put("cluster_id", jid);
        createdPayload.put("rule_id", ruleId);
        createdPayload.put("rule_name", body.ruleName().strip());
        createdPayload.put("description", body.description());
        createdPayload.put("pattern", Engine.validatePattern(body.pattern(), true, true));
        createdPayload.put("replacement", Engine.normalizeReplacement(body.replacement()));
        createdPayload.put("priority", priority);
        createdPayload.put("with_fingerprint", PyCompat.truthy(body.withFingerprint()));
        createdPayload.put("source", LogMaskingRule.REST_LOG_MASKING_SOURCE);
        createdPayload.put("enabled", enabled);
        createdPayload.put("data", body.data());
        createdPayload.put("created_at", now);
        createdPayload.put("updated_at", now);
        assertUniqueEnabledPriority(jid, priority, enabled, null);

        try {
            client.gatewayRequest(jid, "POST", LogMaskingRule.GATEWAY_PATH,
                    LogMaskingRule.cleanForGatewayPush(createdPayload));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        Map<String, Object> created = handler.create(TABLE, createdPayload);
        if (created == null) {
            throw new IllegalArgumentException("failed to create log masking rule");
        }
        return LogMaskingRule.rowToOut(created);
    }

    /**
     * Lists the rules of a cluster with optional {@code enabled}/{@code source} filters, sorting and a
     * case-insensitive search.
     *
     * @param clusterId instance (cluster) id
     * @param query list query
     * @return {@code {"items": [rule dict, ...]}}
     */
    public Map<String, Object> list(String clusterId, LogMaskingRuleListQuery query) {
        String jid = PyCompat.str(clusterId).strip();
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", jid);
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        String source = query.source() == null ? "" : query.source().strip();
        if (!source.isEmpty()) {
            filters.put("source", source);
        }

        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(query.sortBy(), query.sortOrder(),
                LogMaskingRule.ALLOWED_SORT_FIELDS, LogMaskingRule.DEFAULT_LOG_MASKING_ORDER_BY);
        List<Map<String, Object>> rows = handler.listRecords(TABLE, filters, LogMaskingRule.LIST_ALL_CAP, 0, orderBy);

        String searchQuery = query.search() == null ? "" : query.search().strip();
        List<Object> items = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            if (searchQuery.isEmpty() || LogMaskingRule.matchesSearch(row, searchQuery)) {
                items.add(LogMaskingRule.outToDict(LogMaskingRule.rowToOut(row)));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        return out;
    }

    /**
     * Returns one rule.
     *
     * @param clusterId instance (cluster) id
     * @param ruleId rule id
     * @return the rule, empty when not found
     * @throws IllegalArgumentException when the rule id is malformed
     */
    public Optional<LogMaskingRuleOut> get(String clusterId, String ruleId) {
        String jid = PyCompat.str(clusterId).strip();
        String rid = Engine.normalizeRuleId(ruleId);
        return handler.get(TABLE, ruleKey(jid, rid)).map(LogMaskingRule::rowToOut);
    }

    /**
     * Partially updates a rule with the fields explicitly present in the request ({@code exclude_unset}). Pattern
     * structure/performance checks only apply to custom rules; {@code source} cannot be changed.
     *
     * @param clusterId instance (cluster) id
     * @param ruleId rule id
     * @param body update body
     * @return the updated rule (or the unchanged rule when no field is set), empty when not found
     * @throws IllegalArgumentException on validation errors, duplicate enabled priority or Gateway sync failure
     */
    public Optional<LogMaskingRuleOut> update(String clusterId, String ruleId, LogMaskingRuleUpdateBody body) {
        String jid = PyCompat.str(clusterId).strip();
        String rid = Engine.normalizeRuleId(ruleId);
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
        if (updates.isEmpty()) {
            return get(jid, rid);
        }

        Optional<Map<String, Object>> existingRow = handler.get(TABLE, ruleKey(jid, rid));
        if (existingRow.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = existingRow.get();

        if (updates.get("pattern") != null) {
            Object existingSource = AppConfigRowValues.attr(existing, "source", "custom");
            String sourceText = PyCompat.truthy(existingSource) ? PyCompat.str(existingSource) : "custom";
            boolean isCustom = "custom".equals(sourceText.strip().toLowerCase(Locale.ROOT));
            updates.put("pattern", Engine.validatePattern((String) updates.get("pattern"), isCustom, isCustom));
        }
        if (updates.containsKey("replacement")) {
            updates.put("replacement", Engine.normalizeReplacement((String) updates.get("replacement")));
        }
        updates.remove("source");
        if (updates.get("priority") != null) {
            updates.put("priority", AppConfigRowValues.pyInt(updates.get("priority")));
        }
        if (updates.get("with_fingerprint") != null) {
            updates.put("with_fingerprint", PyCompat.truthy(updates.get("with_fingerprint")));
        }

        int mergedPriority = updates.get("priority") != null
                ? AppConfigRowValues.pyInt(updates.get("priority"))
                : AppConfigRowValues.intOrZero(AppConfigRowValues.attr(existing, "priority", 0));
        boolean mergedEnabled = updates.containsKey("enabled")
                ? PyCompat.truthy(updates.get("enabled"))
                : PyCompat.truthy(AppConfigRowValues.attr(existing, "enabled", true));
        assertUniqueEnabledPriority(jid, mergedPriority, mergedEnabled, rid);

        try {
            client.gatewayRequest(jid, "PATCH", LogMaskingRule.GATEWAY_PATH + "/" + rid,
                    new LinkedHashMap<>(updates));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }

        updates.put("updated_at", AppConfigRowValues.utcNow(clock));
        return handler.update(TABLE, ruleKey(jid, rid), updates).map(LogMaskingRule::rowToOut);
    }

    /**
     * Deletes a rule: DELETE on the Gateway first, then the Manager DB row.
     *
     * @param clusterId instance (cluster) id
     * @param ruleId rule id
     * @throws IllegalArgumentException when not found ({@code "log masking rule not found"}), on Gateway sync
     *     failure or when the delete fails
     */
    public void delete(String clusterId, String ruleId) {
        String jid = PyCompat.str(clusterId).strip();
        String rid = Engine.normalizeRuleId(ruleId);
        Optional<Map<String, Object>> existing = handler.get(TABLE, ruleKey(jid, rid));
        if (existing.isEmpty()) {
            throw new IllegalArgumentException("log masking rule not found");
        }
        try {
            client.gatewayRequest(jid, "DELETE", LogMaskingRule.GATEWAY_PATH + "/" + rid, new LinkedHashMap<>());
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": any push failure becomes a ValueError for the router.
            throw AppConfigRowValues.gatewaySyncFailed(exc);
        }
        boolean deleted = handler.delete(TABLE, ruleKey(jid, rid));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete log masking rule");
        }
    }

    private static Map<String, Object> ruleKey(String clusterId, String ruleId) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("cluster_id", clusterId);
        key.put("rule_id", ruleId);
        return key;
    }
}
