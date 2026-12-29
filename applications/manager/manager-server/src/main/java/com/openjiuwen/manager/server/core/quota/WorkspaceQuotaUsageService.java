/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import com.openjiuwen.manager.server.infrastructure.PyStrings;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaUsageListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Port of manager_server/core/quota/workspace_quota_usage.py (class {@code WorkspaceQuotaUsageService}).
 *
 * <p>Pulls the Gateway usage cache into the Manager {@code workspace_quota_usage} table, then queries and returns
 * it with a summary. When the Gateway is unavailable the local cache is kept.
 *
 * @since 2026-12-18
 */
@Service
public class WorkspaceQuotaUsageService {
    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceQuotaUsageService.class);

    private static final String TABLE = QuotaModels.WORKSPACE_QUOTA_USAGE_TABLE_DEF.tableName();

    private static final int MAX_PAGE_SIZE = 100;

    private static final long DEFAULT_SOFT_PERCENT = 80L;

    private static final long DEFAULT_HARD_PERCENT = 100L;

    private final DbHandler handler;

    private final WorkspaceQuotaPolicyService policySvc;

    private final Client gatewayClient;

    /**
     * Creates the service.
     *
     * @param handler Manager database handler
     * @param policySvc workspace quota policy service (policy routing for rows the Gateway did not resolve)
     * @param gatewayClient config push client used for Gateway requests
     */
    public WorkspaceQuotaUsageService(DbHandler handler, WorkspaceQuotaPolicyService policySvc,
            Client gatewayClient) {
        this.handler = handler;
        this.policySvc = policySvc;
        this.gatewayClient = gatewayClient;
    }

    /**
     * Lists usage of a cluster: syncs from the Gateway first, then filters, searches, sorts (used bytes descending)
     * and pages the Manager table.
     *
     * @param clusterId cluster id
     * @param query usage list query
     * @param actorId acting user id
     * @return {@code {items, total, page, page_size, summary}}
     * @throws IllegalArgumentException when the cluster id is blank or the status filter is invalid
     */
    public Map<String, Object> listUsage(String clusterId, WorkspaceQuotaUsageListQuery query, String actorId) {
        String cid = clusterId.strip();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }

        String statusText = query.status() == null ? "" : query.status().strip().toLowerCase(Locale.ROOT);
        String statusFilter = statusText.isEmpty() ? null : statusText;
        if (statusFilter != null && !WorkspaceQuotaUsage.VALID_STATUS.contains(statusFilter)) {
            throw new IllegalArgumentException("status must be ok, warn, or block");
        }

        String userId = query.userId() == null ? "" : query.userId().strip();
        String botId = query.botId() == null ? "" : query.botId().strip();
        syncFromGateway(cid, userId.isEmpty() ? null : userId, query.groupId(), botId.isEmpty() ? null : botId,
                actorId);

        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", cid);
        if (!userId.isEmpty()) {
            filters.put("user_id", userId);
        }
        if (query.groupId() != null) {
            filters.put("group_id", query.groupId());
        }
        if (!botId.isEmpty()) {
            filters.put("bot_id", botId);
        }
        if (statusFilter != null) {
            filters.put("status", statusFilter);
        }

        List<Map<String, Object>> rows = listAll(filters);
        List<Map<String, Object>> items = new ArrayList<>();
        String searchQuery = query.search() == null ? "" : query.search().strip();
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = WorkspaceQuotaUsage.usageDict(row);
            if (searchQuery.isEmpty() || WorkspaceQuotaUsage.matchesUsageSearch(item, searchQuery)) {
                items.add(item);
            }
        }
        items.sort(Comparator
                .<Map<String, Object>>comparingLong(item -> -WorkspaceQuotaPolicy.pyInt(item.get("used_bytes")))
                .thenComparing(item -> (String) item.get("user_id"), PyStrings.CODE_POINT_ORDER)
                .thenComparing(item -> (String) item.get("group_id"), PyStrings.CODE_POINT_ORDER)
                .thenComparing(item -> (String) item.get("bot_id"), PyStrings.CODE_POINT_ORDER));
        Map<String, Object> summary = WorkspaceQuotaUsage.buildSummary(items);
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        int total = items.size();
        long offset = (long) (page - 1) * pageSize;
        List<Map<String, Object>> pageItems = new ArrayList<>();
        for (long i = offset; i < Math.min(total, offset + pageSize); i++) {
            pageItems.add(items.get((int) i));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", pageItems);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        out.put("summary", summary);
        return out;
    }

    /**
     * Pulls the Gateway usage cache and upserts it. When the Gateway is unavailable the local cache is kept.
     */
    private void syncFromGateway(String clusterId, String userId, String groupId, String botId, String actorId) {
        List<Map<String, Object>> policies = policySvc.listEnabled(clusterId);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("limit", WorkspaceQuotaUsage.GATEWAY_PAGE);
        if (userId != null && !userId.isEmpty()) {
            params.put("user_id", userId);
        }
        if (groupId != null) {
            params.put("group_id", groupId);
        }
        if (botId != null && !botId.isEmpty()) {
            params.put("bot_id", botId);
        }
        String path = WorkspaceQuotaUsage.GATEWAY_PATH + "?" + WorkspaceQuotaUsage.urlencode(params);
        Map<String, Object> ack;
        try {
            ack = gatewayClient.gatewayRequest(clusterId, "GET", path, new LinkedHashMap<>());
        } catch (Exception exc) {
            // Boundary mirroring Python "except Exception": an unavailable Gateway keeps the local cache.
            if (exc instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            LOG.warn("workspace quota usage sync skipped cluster_id={}: {}", clusterId, exc.getMessage());
            return;
        }
        Object result = ack == null ? null : ack.get("result");
        List<Map<String, Object>> batch = extractItems(result);
        for (Map<String, Object> raw : batch) {
            upsertRow(clusterId, raw, policies, actorId);
        }
        if (!batch.isEmpty()) {
            LOG.info("workspace quota usage synced cluster_id={} count={}", clusterId, batch.size());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractItems(Object result) {
        List<Map<String, Object>> out = new ArrayList<>();
        Object items = result;
        if (result instanceof Map) {
            items = ((Map<String, Object>) result).get("items");
        }
        if (items instanceof List) {
            for (Object item : (List<?>) items) {
                if (item instanceof Map) {
                    out.add((Map<String, Object>) item);
                }
            }
        }
        return out;
    }

    private void upsertRow(String clusterId, Map<String, Object> raw, List<Map<String, Object>> policies,
            String actorId) {
        String userId = WorkspaceQuotaUsage.asStr(raw.get("user_id")).strip();
        String groupId = WorkspaceQuotaUsage.asStr(raw.get("group_id"));
        String botId = WorkspaceQuotaUsage.asStr(raw.get("bot_id")).strip();
        if (userId.isEmpty() || botId.isEmpty()) {
            return;
        }
        long usedBytes = Math.max(WorkspaceQuotaUsage.asInt(raw.get("used_bytes")), 0L);
        Object reportedAt = WorkspaceQuotaUsage.parseReportedAt(raw.get("reported_at"));

        Object rawLimit = raw.get("limit_bytes");
        String sourcePolicyId = WorkspaceQuotaUsage.asStr(raw.get("source_policy_id")).strip();
        String status = WorkspaceQuotaUsage.asStr(raw.get("status")).strip().toLowerCase(Locale.ROOT);
        long limitBytes;

        if (rawLimit == null || sourcePolicyId.isEmpty() || !WorkspaceQuotaUsage.VALID_STATUS.contains(status)) {
            Optional<Map<String, Object>> chosen = WorkspaceQuotaPolicy.selectEffectivePolicy(
                    policies, userId, groupId, botId);
            if (chosen.isEmpty()) {
                limitBytes = -1L;
                sourcePolicyId = "";
                status = "ok";
            } else {
                Map<String, Object> policy = chosen.get();
                limitBytes = WorkspaceQuotaUsage.asInt(WorkspaceQuotaPolicy.g(policy, "limit_bytes"), -1L);
                sourcePolicyId = WorkspaceQuotaUsage.asStr(WorkspaceQuotaPolicy.g(policy, "policy_id"));
                long softPercent = WorkspaceQuotaUsage.asInt(
                        WorkspaceQuotaPolicy.g(policy, "soft_percent"), DEFAULT_SOFT_PERCENT);
                long hardPercent = WorkspaceQuotaUsage.asInt(
                        WorkspaceQuotaPolicy.g(policy, "hard_percent"), DEFAULT_HARD_PERCENT);
                status = WorkspaceQuotaUsage.usageStatus(usedBytes, limitBytes, softPercent, hardPercent);
            }
        } else {
            limitBytes = WorkspaceQuotaUsage.asInt(rawLimit, -1L);
        }

        Object now = Utils.utcNow();
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("cluster_id", clusterId);
        key.put("user_id", userId);
        key.put("group_id", groupId);
        key.put("bot_id", botId);
        Optional<Map<String, Object>> existing = handler.get(TABLE, key);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("used_bytes", usedBytes);
        payload.put("limit_bytes", limitBytes);
        payload.put("source_policy_id", sourcePolicyId.isEmpty() ? "unknown" : sourcePolicyId);
        payload.put("status", status);
        payload.put("reported_at", reportedAt);
        payload.put("updated_at", now);
        payload.put("updated_by", actorId);
        if (existing.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>(key);
            row.putAll(payload);
            row.put("created_at", now);
            row.put("created_by", actorId);
            handler.create(TABLE, row);
            return;
        }
        handler.update(TABLE, key, payload);
    }

    private List<Map<String, Object>> listAll(Map<String, Object> filters) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int offset = 0;
        Map<String, Object> effectiveFilters = filters == null || filters.isEmpty() ? null : filters;
        while (true) {
            List<Map<String, Object>> batch = handler.listRecords(
                    TABLE, effectiveFilters, WorkspaceQuotaUsage.PAGE, offset);
            rows.addAll(batch);
            if (batch.size() < WorkspaceQuotaUsage.PAGE) {
                return rows;
            }
            offset += WorkspaceQuotaUsage.PAGE;
        }
    }
}
