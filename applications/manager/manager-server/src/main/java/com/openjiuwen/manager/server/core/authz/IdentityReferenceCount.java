/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.authz;

import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.QuotaModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of manager_server/core/authz/identity_reference_count.py.
 *
 * <p>Identity reference counting (IAAA): before a user or organisation is deleted or disabled, checks whether
 * the manager side still references it (instance admission grants, authorisation scopes via {@code match_expr},
 * quota policies).
 *
 * @since 2026-12-18
 */
@Component
public class IdentityReferenceCount {
    private static final int CAP = 100_000;

    private static final List<Map.Entry<String, Boolean>> ORDER_BY_ID = List.of(Map.entry("id", Boolean.FALSE));

    /**
     * Creates the bean.
     */
    public IdentityReferenceCount() {
        // Stateless: the database handler is passed per call as in Python.
    }

    private static Object g(Map<String, ?> row, String key) {
        return row == null ? null : row.get(key);
    }

    private int countMatchExprRefs(DbHandler handler, String table, String field, String literal) {
        int count = 0;
        int offset = 0;
        while (true) {
            List<Map<String, Object>> rows = handler.listRecords(table, Map.of(), CAP, offset, ORDER_BY_ID);
            if (rows.isEmpty()) {
                break;
            }
            for (Map<String, Object> row : rows) {
                if (MatchExpr.matchExprMentionsValue(g(row, "match_expr"), field, literal)) {
                    count += 1;
                }
            }
            if (rows.size() < CAP) {
                break;
            }
            offset += CAP;
        }
        return count;
    }

    private Map<String, Object> countIdentityReferences(DbHandler handler, String subjectType, String subjectId,
            String matchField, String idKey) {
        String sid = subjectId == null ? "" : subjectId.strip();
        if (sid.isEmpty()) {
            throw new IllegalArgumentException(idKey + " is required");
        }

        Map<String, Object> grantFilters = new LinkedHashMap<>();
        grantFilters.put("subject_type", subjectType);
        grantFilters.put("subject_id", sid);
        int instanceGrants = handler.listRecords(InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF.tableName(),
                grantFilters, CAP, 0).size();

        int agentResources = countMatchExprRefs(handler,
                InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(), matchField, sid);
        int serviceResources = countMatchExprRefs(handler,
                InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName(), matchField, sid);
        int workspaceQuotaPolicies = countMatchExprRefs(handler,
                QuotaModels.WORKSPACE_QUOTA_POLICY_TABLE_DEF.tableName(), matchField, sid);
        int teamQuotaPolicies = countMatchExprRefs(handler,
                QuotaModels.TEAM_QUOTA_POLICY_TABLE_DEF.tableName(), matchField, sid);

        int total = instanceGrants + agentResources + serviceResources + workspaceQuotaPolicies
                + teamQuotaPolicies;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(idKey, sid);
        out.put("total", total);
        out.put("instance_grants", instanceGrants);
        out.put("agent_resources", agentResources);
        out.put("service_resources", serviceResources);
        out.put("workspace_quota_policies", workspaceQuotaPolicies);
        out.put("team_quota_policies", teamQuotaPolicies);
        return out;
    }

    /**
     * Counts references to an organisation identity in the manager database (admission grants, authorisation
     * scopes, quota policies).
     *
     * @param handler database handler
     * @param groupId organisation (group) id
     * @return {@code {group_id, total, instance_grants, agent_resources, service_resources,
     *     workspace_quota_policies, team_quota_policies}}
     * @throws IllegalArgumentException when the group id is blank ({@code "group_id is required"})
     */
    public Map<String, Object> countOrgReferences(DbHandler handler, String groupId) {
        return countIdentityReferences(handler, InstanceGrantServiceModule.SUBJECT_ORG, groupId, "group_id",
                "group_id");
    }

    /**
     * Counts references to a user identity in the manager database (admission grants, authorisation scopes,
     * quota policies).
     *
     * @param handler database handler
     * @param userId user id
     * @return {@code {user_id, total, instance_grants, agent_resources, service_resources,
     *     workspace_quota_policies, team_quota_policies}}
     * @throws IllegalArgumentException when the user id is blank ({@code "user_id is required"})
     */
    public Map<String, Object> countUserReferences(DbHandler handler, String userId) {
        return countIdentityReferences(handler, InstanceGrantServiceModule.SUBJECT_USER, userId, "user_id",
                "user_id");
    }
}
