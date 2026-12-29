/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateCreateBody;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateListQuery;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateOut;
import com.openjiuwen.manager.server.schemas.A2AAccessPolicyTemplateUpdateBody;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of manager_server/core/template/a2a_access_policy_template.py {@code A2AAccessPolicyTemplateService}.
 *
 * <p>Manager-owned outbound A2A access policy CRUD. A policy lists A2A outbound templates (allowlist or
 * denylist); agent templates reference policies through their {@code a2a_access_policy} slot.
 *
 * @since 2026-12-18
 */
@Service
public class A2AAccessPolicyTemplateService {
    private static final String KIND = "a2a_access_policies";

    private static final List<Map.Entry<String, Boolean>> ORDER_BY_ID_ASC = List.of(Map.entry("id", false));

    private final DbHandler handler;

    private final PushTemplateToGateway pushTemplateToGateway;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway push helper
     */
    public A2AAccessPolicyTemplateService(DbHandler handler, PushTemplateToGateway pushTemplateToGateway) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
    }

    private void validateMembers(List<String> memberTemplateIds) {
        List<String> missing = new ArrayList<>();
        for (String templateId : memberTemplateIds) {
            if (handler.get(A2aAccessPolicyTemplate.AGENT_TABLE, Map.of("template_id", templateId)).isEmpty()) {
                missing.add(templateId);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("unknown a2a outbound template ids: " + String.join(", ", missing));
        }
    }

    /**
     * Reference count: number of agent templates whose {@code a2a_access_policy} slot references the policy.
     */
    private Map<String, Integer> referenceCounts() {
        return pushTemplateToGateway.countAgentTemplateReferenceCounts(
                handler, Set.of(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT));
    }

    /**
     * Creates a policy (revision 1).
     *
     * @param body create body
     * @return the created policy
     * @throws IllegalArgumentException when a member template does not exist
     */
    public A2AAccessPolicyTemplateOut create(A2AAccessPolicyTemplateCreateBody body) {
        validateMembers(body.memberTemplateIds());
        Object now = Utils.utcNow();
        Map<String, Object> values = new LinkedHashMap<>(body.modelDump());
        values.put("policy_id", Utils.newUuid4());
        values.put("revision", 1);
        values.put("created_at", now);
        values.put("updated_at", now);
        return A2aAccessPolicyTemplate.rowToOut(handler.create(A2aAccessPolicyTemplate.TABLE, values));
    }

    /**
     * Reads one policy.
     *
     * @param policyId policy id
     * @return the policy, or empty when unknown
     */
    public Optional<A2AAccessPolicyTemplateOut> get(String policyId) {
        Optional<Map<String, Object>> row = handler.get(A2aAccessPolicyTemplate.TABLE, Map.of("policy_id", policyId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Integer> counts = referenceCounts();
        return Optional.of(A2aAccessPolicyTemplate.rowToOut(row.get(), counts.getOrDefault(policyId, 0)));
    }

    /**
     * Lists policies with paging, filters, sorting and an in-process search fallback.
     *
     * @param query list query
     * @return {@code items}, {@code total}, {@code page}, {@code page_size}
     */
    public Map<String, Object> listTemplates(A2AAccessPolicyTemplateListQuery query) {
        Map<String, Integer> referenceCounts = referenceCounts();
        Map<String, Object> filters = new LinkedHashMap<>();
        if (query.enabled() != null) {
            filters.put("enabled", query.enabled());
        }
        if (query.mode() != null) {
            filters.put("mode", A2aAccessPolicyTemplate.wireValue(query.mode()));
        }
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(
                query.sortBy(), query.sortOrder(), A2aAccessPolicyTemplate.ALLOWED_SORT_FIELDS);
        String search = query.search() == null ? "" : query.search().strip();
        int page = query.page();
        int pageSize = query.pageSize();
        List<Map<String, Object>> items = new ArrayList<>();
        long total;
        if (!search.isEmpty()) {
            List<Map<String, Object>> rows = handler.listRecords(
                    A2aAccessPolicyTemplate.TABLE, filters, A2aAccessPolicyTemplate.LIST_ALL_CAP, 0, orderBy);
            for (Map<String, Object> row : rows) {
                if (A2aAccessPolicyTemplate.matchesSearch(row, search)) {
                    items.add(A2aAccessPolicyTemplate.outDict(
                            row, referenceCounts.getOrDefault(String.valueOf(row.get("policy_id")), 0)));
                }
            }
            total = items.size();
            int offset = (page - 1) * pageSize;
            items = slice(items, offset, pageSize);
        } else {
            int offset = (page - 1) * pageSize;
            List<Map<String, Object>> rows = handler.listRecords(
                    A2aAccessPolicyTemplate.TABLE, filters, pageSize, offset, orderBy);
            for (Map<String, Object> row : rows) {
                items.add(A2aAccessPolicyTemplate.outDict(
                        row, referenceCounts.getOrDefault(String.valueOf(row.get("policy_id")), 0)));
            }
            total = handler.countRecords(A2aAccessPolicyTemplate.TABLE, filters);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("items", items);
        result.put("total", total);
        result.put("page", page);
        result.put("page_size", pageSize);
        return result;
    }

    /**
     * Partially updates a policy, bumps its revision, pushes it to the referencing gateways and reconciles the
     * A2A projection there.
     *
     * @param policyId policy id
     * @param body update body; only the fields that were set are applied
     * @return the updated policy, or empty when unknown
     */
    public Optional<A2AAccessPolicyTemplateOut> update(String policyId, A2AAccessPolicyTemplateUpdateBody body) {
        Optional<Map<String, Object>> existing = handler.get(
                A2aAccessPolicyTemplate.TABLE, Map.of("policy_id", policyId));
        if (existing.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> updates = new LinkedHashMap<>(body.modelDumpExcludeUnset());
        if (updates.containsKey("member_template_ids")) {
            @SuppressWarnings("unchecked")
            List<String> members = (List<String>) updates.get("member_template_ids");
            validateMembers(members);
        }
        if (updates.isEmpty()) {
            Map<String, Integer> counts = referenceCounts();
            return Optional.of(A2aAccessPolicyTemplate.rowToOut(existing.get(), counts.getOrDefault(policyId, 0)));
        }
        updates.put("revision", toLong(existing.get().get("revision")) + 1);
        updates.put("updated_at", Utils.utcNow());
        Optional<Map<String, Object>> row = handler.update(
                A2aAccessPolicyTemplate.TABLE, Map.of("policy_id", policyId), updates);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> syncPayload = A2aAccessPolicyTemplate.rowToSync(row.get());
        syncPayload.remove("policy_id");
        pushTemplateToGateway.updateTemplateOnReferencingGateways(handler, KIND, policyId, syncPayload);
        Map<String, Integer> counts = referenceCounts();
        pushTemplateToGateway.reconcileA2aProjectionOnReferencingGateways(handler, policyId);
        return Optional.of(A2aAccessPolicyTemplate.rowToOut(row.get(), counts.getOrDefault(policyId, 0)));
    }

    /**
     * Deletes a policy unless an agent template still references it.
     *
     * @param policyId policy id
     * @return whether a row was deleted ({@code false} when unknown)
     * @throws IllegalArgumentException when an agent template references the policy
     */
    public boolean delete(String policyId) {
        Optional<Map<String, Object>> existing = handler.get(
                A2aAccessPolicyTemplate.TABLE, Map.of("policy_id", policyId));
        if (existing.isEmpty()) {
            return false;
        }
        int offset = 0;
        while (true) {
            List<Map<String, Object>> agentTemplates = handler.listRecords(
                    A2aAccessPolicyTemplate.AGENT_TEMPLATE_TABLE, Map.of(),
                    A2aAccessPolicyTemplate.REFERENCE_SCAN_PAGE_SIZE, offset, ORDER_BY_ID_ASC);
            for (Map<String, Object> row : agentTemplates) {
                Set<Map.Entry<String, String>> pairs = PushTemplateToGateway.slotTemplatePairsFromTemplateRef(
                        TemplateRef.readTemplateRefFromRow(row));
                if (pairs.contains(Map.entry(TemplateSlotSchemas.A2A_ACCESS_POLICY_SLOT, policyId))) {
                    throw new IllegalArgumentException("a2a access policy is referenced by an agent template");
                }
            }
            if (agentTemplates.size() < A2aAccessPolicyTemplate.REFERENCE_SCAN_PAGE_SIZE) {
                break;
            }
            offset += agentTemplates.size();
        }
        pushTemplateToGateway.deleteTemplateOnReferencingGateways(handler, KIND, policyId);
        return handler.delete(A2aAccessPolicyTemplate.TABLE, Map.of("policy_id", policyId));
    }

    private static List<Map<String, Object>> slice(List<Map<String, Object>> items, int offset, int size) {
        int from = Math.max(0, Math.min(offset, items.size()));
        int to = Math.max(from, Math.min(from + size, items.size()));
        return new ArrayList<>(items.subList(from, to));
    }

    private static long toLong(Object value) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
