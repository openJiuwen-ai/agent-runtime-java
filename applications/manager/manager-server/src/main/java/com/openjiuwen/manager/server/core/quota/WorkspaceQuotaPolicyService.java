/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.quota;

import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.APPROVAL_LOCK_ALLOWED_FIELDS;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.GATEWAY_COLLECTION;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.PAGE;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.SOURCE_MANUAL;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.g;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.pyInt;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.strOrEmpty;
import static com.openjiuwen.manager.server.core.quota.WorkspaceQuotaPolicy.truthy;

import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.manager.server.schemas.WorkspaceQuotaPolicyListQuery;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Port of manager_server/core/quota/workspace_quota_policy.py (class {@code WorkspaceQuotaPolicyService}).
 *
 * <p>CRUD of workspace quota policies per cluster. Every write is pushed to the cluster Gateway first and written to
 * the Manager table only after the Gateway accepted it. Validation failures raise
 * {@link IllegalArgumentException} (Python {@code ValueError}) with the Python message.
 *
 * @since 2026-12-18
 */
@Service
public class WorkspaceQuotaPolicyService {
    private static final String TABLE = QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName();

    private static final int MAX_PAGE_SIZE = 200;

    private final DbHandler handler;

    private final Client gatewayClient;

    /**
     * Creates the service.
     *
     * @param handler Manager database handler
     * @param gatewayClient config push client used for Gateway requests
     */
    public WorkspaceQuotaPolicyService(DbHandler handler, Client gatewayClient) {
        this.handler = handler;
        this.gatewayClient = gatewayClient;
    }

    /**
     * Lists the policies of a cluster. Filtering, sorting and pagination happen in the service; the default order is
     * priority ascending.
     *
     * @param clusterId cluster id
     * @param query list query
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listPolicies(String clusterId, WorkspaceQuotaPolicyListQuery query) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId.strip());
        String policyId = query.policyId() == null ? "" : query.policyId().strip();
        if (!policyId.isEmpty()) {
            filters.put("policy_id", policyId);
        }
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        List<Map<String, Object>> rows = listAll(filters);
        String searchQuery = query.search() == null ? "" : query.search().strip();
        if (!searchQuery.isEmpty()) {
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                if (WorkspaceQuotaPolicy.matchesSearch(row, searchQuery)) {
                    matched.add(row);
                }
            }
            rows = matched;
        }
        WorkspaceQuotaPolicy.sortRows(rows, query.sortBy(), query.sortOrder());
        int page = Math.max(query.page(), 1);
        int pageSize = Math.min(Math.max(query.pageSize(), 1), MAX_PAGE_SIZE);
        int total = rows.size();
        long offset = (long) (page - 1) * pageSize;
        List<Map<String, Object>> items = new ArrayList<>();
        for (long i = offset; i < Math.min(total, offset + pageSize); i++) {
            items.add(WorkspaceQuotaPolicy.policyDict(rows.get((int) i)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("page_size", pageSize);
        return out;
    }

    /**
     * Resolves the effective quota of a user in a group/bot.
     *
     * @param clusterId cluster id
     * @param userId user id
     * @param groupId group id
     * @param botId bot id
     * @return the effective quota, or empty when no enabled policy matches
     */
    public Optional<Map<String, Object>> effective(String clusterId, String userId, String groupId, String botId) {
        String cid = clusterId.strip();
        List<Map<String, Object>> rows = listEnabled(cid);
        Optional<Map<String, Object>> chosen = WorkspaceQuotaPolicy.selectEffectivePolicy(
                rows, userId, groupId, botId);
        if (chosen.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> body = WorkspaceQuotaPolicy.policyDict(chosen.get());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", cid);
        out.put("user_id", userId);
        out.put("group_id", groupId);
        out.put("bot_id", botId);
        out.put("limit_bytes", body.get("limit_bytes"));
        out.put("source_policy_id", body.get("policy_id"));
        out.put("soft_percent", body.get("soft_percent"));
        out.put("hard_percent", body.get("hard_percent"));
        return Optional.of(out);
    }

    /**
     * Creates an administrator (manual) policy. Python defaults: {@code priority=0}, {@code soft_percent=80},
     * {@code hard_percent=100}, {@code policy_desc=None}, {@code match_expr=None}.
     *
     * @param clusterId cluster id
     * @param policyName policy name
     * @param policyDesc optional description
     * @param matchExpr match expression (string, list or null)
     * @param priority priority (must be &gt;= 0)
     * @param limitBytes limit in bytes (-1 unlimited, 0 zero quota)
     * @param softPercent soft threshold percent
     * @param hardPercent hard threshold percent
     * @param sourceOrderNum must be blank; only the approval flow may set it
     * @param actorId acting user id
     * @return the created policy dict
     */
    public Map<String, Object> create(String clusterId, String policyName, String policyDesc, Object matchExpr,
            int priority, long limitBytes, int softPercent, int hardPercent, String sourceOrderNum, String actorId) {
        String cid = clusterId.strip();
        if (cid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }
        if (sourceOrderNum != null && !sourceOrderNum.strip().isEmpty()) {
            throw new IllegalArgumentException("source_order_num can only be set by the approval flow");
        }
        WorkspaceQuotaPolicy.requireAdminPriority(priority);
        String name = WorkspaceQuotaPolicy.normalizePolicyName(policyName);
        String desc = WorkspaceQuotaPolicy.normalizePolicyDesc(policyDesc);
        Object expr = MatchExpr.validateMatchExpr(matchExpr);
        WorkspaceQuotaPolicy.requireLimit(limitBytes);
        WorkspaceQuotaPolicy.requirePercents(softPercent, hardPercent);
        assertUnique(cid, expr, priority, true, null);
        Object now = Utils.utcNow();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", cid);
        row.put("policy_id", Utils.newUuid4());
        row.put("policy_name", name);
        row.put("policy_desc", desc);
        row.put("match_expr", expr);
        row.put("priority", priority);
        row.put("limit_bytes", limitBytes);
        row.put("soft_percent", softPercent);
        row.put("hard_percent", hardPercent);
        row.put("source", SOURCE_MANUAL);
        row.put("source_order_num", null);
        row.put("enabled", true);
        row.put("created_at", now);
        row.put("created_by", actorId);
        row.put("updated_at", now);
        row.put("updated_by", actorId);
        pushUpsert(row);
        Map<String, Object> created = handler.create(TABLE, row);
        if (created == null) {
            throw new IllegalArgumentException("failed to create workspace quota policy");
        }
        return WorkspaceQuotaPolicy.policyDict(created);
    }

    /**
     * Applies a partial update. Approval-sourced policies are locked: only {@code enabled} may change.
     *
     * @param policyId policy id
     * @param changes changed fields (wire names), as {@code model_dump(exclude_unset=True)}
     * @param actorId acting user id
     * @param clusterId when non-null, the policy must belong to this cluster
     * @return the updated policy dict, or empty when the policy does not exist (in this cluster)
     */
    public Optional<Map<String, Object>> update(String policyId, Map<String, ?> changes, String actorId,
            String clusterId) {
        String pid = policyId.strip();
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("policy_id", pid));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> existing = found.get();
        if (clusterId != null && !strOrEmpty(g(existing, "cluster_id")).equals(clusterId.strip())) {
            return Optional.empty();
        }
        Map<String, Object> current = WorkspaceQuotaPolicy.policyDict(existing);
        boolean locked = WorkspaceQuotaPolicy.isApprovalSourced(existing);
        if (locked) {
            TreeSet<String> forbidden = new TreeSet<>(changes.keySet());
            forbidden.removeAll(APPROVAL_LOCK_ALLOWED_FIELDS);
            if (!forbidden.isEmpty()) {
                throw new IllegalArgumentException(
                        "approval-sourced policy is locked; only enabled can be changed "
                                + "(refused: " + String.join(", ", forbidden) + ")");
            }
        }
        Map<String, Object> merged = new LinkedHashMap<>(current);
        if (changes.containsKey("policy_name")) {
            merged.put("policy_name", WorkspaceQuotaPolicy.normalizePolicyName(changes.get("policy_name")));
        }
        if (changes.containsKey("policy_desc")) {
            merged.put("policy_desc", WorkspaceQuotaPolicy.normalizePolicyDesc(changes.get("policy_desc")));
        }
        if (changes.containsKey("match_expr")) {
            merged.put("match_expr", MatchExpr.validateMatchExpr(changes.get("match_expr")));
        }
        if (changes.containsKey("priority")) {
            int priority = (int) pyInt(changes.get("priority"));
            merged.put("priority", priority);
            if (!locked) {
                WorkspaceQuotaPolicy.requireAdminPriority(priority);
            }
        }
        if (changes.containsKey("limit_bytes")) {
            long limitBytes = pyInt(changes.get("limit_bytes"));
            merged.put("limit_bytes", limitBytes);
            WorkspaceQuotaPolicy.requireLimit(limitBytes);
        }
        if (changes.containsKey("soft_percent")) {
            merged.put("soft_percent", (int) pyInt(changes.get("soft_percent")));
        }
        if (changes.containsKey("hard_percent")) {
            merged.put("hard_percent", (int) pyInt(changes.get("hard_percent")));
        }
        if (changes.containsKey("enabled")) {
            merged.put("enabled", truthy(changes.get("enabled")));
        }
        WorkspaceQuotaPolicy.requirePercents(pyInt(merged.get("soft_percent")), pyInt(merged.get("hard_percent")));
        if (truthy(merged.get("enabled"))) {
            assertUnique(strOrEmpty(merged.get("cluster_id")), merged.get("match_expr"),
                    pyInt(merged.get("priority")), true, pid);
        }
        Object now = Utils.utcNow();
        merged.put("updated_at", now);
        merged.put("updated_by", actorId);
        pushUpsert(merged);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policy_name", merged.get("policy_name"));
        data.put("policy_desc", merged.get("policy_desc"));
        data.put("match_expr", merged.get("match_expr"));
        data.put("priority", merged.get("priority"));
        data.put("limit_bytes", merged.get("limit_bytes"));
        data.put("soft_percent", merged.get("soft_percent"));
        data.put("hard_percent", merged.get("hard_percent"));
        data.put("enabled", merged.get("enabled"));
        data.put("updated_at", now);
        data.put("updated_by", actorId);
        Optional<Map<String, Object>> updated = handler.update(TABLE, Map.of("policy_id", pid), data);
        if (updated.isEmpty()) {
            throw new IllegalArgumentException("failed to update workspace quota policy");
        }
        return Optional.of(WorkspaceQuotaPolicy.policyDict(updated.get()));
    }

    /**
     * Deletes a policy (Gateway first, then the Manager row).
     *
     * @param policyId policy id
     * @param clusterId when non-null, the policy must belong to this cluster
     * @throws IllegalArgumentException "workspace quota policy not found" or a sync/delete failure
     */
    public void delete(String policyId, String clusterId) {
        String pid = policyId.strip();
        Optional<Map<String, Object>> found = handler.get(TABLE, Map.of("policy_id", pid));
        if (found.isEmpty()) {
            throw new IllegalArgumentException("workspace quota policy not found");
        }
        Map<String, Object> existing = found.get();
        if (clusterId != null && !strOrEmpty(g(existing, "cluster_id")).equals(clusterId.strip())) {
            throw new IllegalArgumentException("workspace quota policy not found");
        }
        String ownerCluster = strOrEmpty(g(existing, "cluster_id"));
        pushDelete(ownerCluster, pid);
        boolean deleted = handler.delete(TABLE, Map.of("policy_id", pid));
        if (!deleted) {
            throw new IllegalArgumentException("failed to delete workspace quota policy");
        }
    }

    private void assertUnique(String clusterId, Object matchExpr, long priority, boolean enabled,
            String excludePolicyId) {
        if (!enabled) {
            return;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("enabled", true);
        List<Map<String, Object>> rows = listAll(filters);
        String key = MatchExpr.matchKey(matchExpr);
        boolean full = WorkspaceQuotaPolicy.isFullMatch(matchExpr);
        for (Map<String, Object> row : rows) {
            String pid = strOrEmpty(g(row, "policy_id"));
            if (excludePolicyId != null && !excludePolicyId.isEmpty() && pid.equals(excludePolicyId)) {
                continue;
            }
            // The negative domain may hold several policies with the same priority (approval policies all use -1);
            // a non-negative priority stays unique within the cluster.
            if (priority >= 0 && pyInt(g(row, "priority", 0)) == priority) {
                throw new IllegalArgumentException("priority already used by an enabled policy in this cluster");
            }
            if (MatchExpr.matchKey(g(row, "match_expr")).equals(key)) {
                throw new IllegalArgumentException("match_expr already used by an enabled policy in this cluster");
            }
            if (full && WorkspaceQuotaPolicy.isFullMatch(g(row, "match_expr"))) {
                throw new IllegalArgumentException("full-match policy already exists in this cluster");
            }
        }
    }

    /**
     * Lists every enabled policy of a cluster, for cross-service routing such as usage synthesis.
     *
     * @param clusterId cluster id
     * @return enabled policy rows; empty when the cluster id is blank
     */
    public List<Map<String, Object>> listEnabled(String clusterId) {
        String cid = clusterId.strip();
        if (cid.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", cid);
        filters.put("enabled", true);
        return listAll(filters);
    }

    private List<Map<String, Object>> listAll(Map<String, Object> filters) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int offset = 0;
        Map<String, Object> effectiveFilters = filters == null || filters.isEmpty() ? null : filters;
        while (true) {
            List<Map<String, Object>> batch = handler.listRecords(TABLE, effectiveFilters, PAGE, offset);
            rows.addAll(batch);
            if (batch.size() < PAGE) {
                return rows;
            }
            offset += PAGE;
        }
    }

    private void pushUpsert(Map<String, Object> row) {
        try {
            gatewayClient.gatewayRequest(strOrEmpty(row.get("cluster_id")), "PUT", GATEWAY_COLLECTION,
                    WorkspaceQuotaPolicy.gatewayBody(row));
        } catch (Exception exc) {
            // Boundary mirroring Python "except Exception": any Gateway failure aborts the write as a ValueError.
            restoreInterrupt(exc);
            throw new IllegalArgumentException("failed to sync to gateway: " + message(exc), exc);
        }
    }

    private void pushDelete(String clusterId, String policyId) {
        try {
            gatewayClient.gatewayRequest(clusterId, "DELETE", GATEWAY_COLLECTION + "/" + policyId,
                    new LinkedHashMap<>());
        } catch (Exception exc) {
            // Boundary mirroring Python "except Exception": any Gateway failure aborts the delete as a ValueError.
            restoreInterrupt(exc);
            throw new IllegalArgumentException("failed to sync to gateway: " + message(exc), exc);
        }
    }

    private static void restoreInterrupt(Exception exc) {
        if (exc instanceof InterruptedException) {
            Thread.currentThread().interrupt();
        }
    }

    private static String message(Exception exc) {
        String msg = exc.getMessage();
        return msg == null ? "" : msg;
    }
}
