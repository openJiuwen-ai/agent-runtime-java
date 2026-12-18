/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import static com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceServiceModule.g;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceServiceModule.grantOut;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceServiceModule.text;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceAgentResourceServiceModule.truthy;

import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.core.template.AgentTemplateService;
import com.openjiuwen.manager.server.core.template.PushAgentTemplateToGateway;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.ResourceId;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * Port of manager_server/core/instance_resource/instance_agent_resource_service.py.
 *
 * <p>Instance agent grants ({@code instance_agent_resource}): granting a template to an instance instantiates it.
 * Python {@code ValueError} maps to {@link IllegalArgumentException} and {@code LookupError} to
 * {@link NoSuchElementException}; the router maps them to HTTP 400 and 404.
 *
 * @since 2026-12-18
 */
@Service
public class InstanceAgentResourceService {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceAgentResourceService.class);

    private static final String GRANT = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();

    private static final String AGENT_TPL = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();

    private static final int CAP = 100_000;

    private static final Set<String> ALLOWED_GRANT_SORT_FIELDS = Set.of(
            "resource_id",
            "resource_name",
            "granted_by",
            "expires_at",
            "enabled",
            "updated_at",
            "ref_template_id");

    private final DbHandler handler;

    private final AgentTemplateService tpl;

    private final PushAgentTemplateToGateway gatewayPush;

    private final InstanceGrantServiceModule instanceGrants;

    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler database handler
     * @param tpl agent template service
     * @param gatewayPush gateway push functions of {@code push_agent_template_to_gateway.py}
     * @param instanceGrants module functions of {@code instance_grant_service.py}
     * @param clockProvider optional clock (defaults to the system UTC clock)
     */
    public InstanceAgentResourceService(DbHandler handler, AgentTemplateService tpl,
            PushAgentTemplateToGateway gatewayPush, InstanceGrantServiceModule instanceGrants,
            ObjectProvider<Clock> clockProvider) {
        this.handler = handler;
        this.tpl = tpl;
        this.gatewayPush = gatewayPush;
        this.instanceGrants = instanceGrants;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
    }

    private void deleteWhere(String table, Map<String, Object> filters, String pkField) {
        List<Map<String, Object>> rows = handler.listRecords(table, filters, CAP, 0);
        for (Map<String, Object> r : rows) {
            Map<String, Object> pk = new HashMap<>();
            pk.put(pkField, g(r, pkField));
            handler.delete(table, pk);
        }
    }

    /**
     * Lists the grants of a template, optionally limited to one instance.
     *
     * @param templateId agent template id
     * @param clusterId instance id or null/empty for all instances
     * @return grants in API shape
     */
    public List<Map<String, Object>> listGrants(String templateId, String clusterId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("ref_template_id", templateId);
        if (clusterId != null && !clusterId.isEmpty()) {
            filters.put("cluster_id", clusterId);
        }
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            out.add(grantOut(r));
        }
        return out;
    }

    /**
     * Lists the grants of a template across all instances.
     *
     * @param templateId agent template id
     * @return grants in API shape
     */
    public List<Map<String, Object>> listGrants(String templateId) {
        return listGrants(templateId, null);
    }

    /**
     * Creates an agent resource on an instance.
     *
     * @param clusterId instance id
     * @param templateId referenced agent template id
     * @param matchExprs match expressions (must not be empty)
     * @param resourceId optional caller-chosen resource id (generated when blank)
     * @param resourceName resource name
     * @param resourceDesc resource description
     * @param grantedBy granting principal
     * @param enabled whether the resource is enabled
     * @param expiresAt optional expiry
     * @param data free-form data
     * @return the grants of the template on the instance after the write
     * @throws IllegalArgumentException when the input is invalid (Python {@code ValueError})
     * @throws AppError {@code resource_id_invalid} (400) or {@code resource_id_already_exists} (409)
     */
    public List<Map<String, Object>> createResource(String clusterId, String templateId, List<?> matchExprs,
            String resourceId, String resourceName, String resourceDesc, String grantedBy, boolean enabled,
            OffsetDateTime expiresAt, Map<String, Object> data) {
        if (matchExprs == null || matchExprs.isEmpty()) {
            throw new IllegalArgumentException("match_exprs must not be empty");
        }
        String rid = blankToNull(resourceId);
        if (rid != null) {
            if (!ResourceId.isValidResourceId(rid)) {
                throw new AppError(ErrorCodes.RESOURCE_ID_INVALID, 400, Map.of("resource_id", rid));
            }
            // resource_id is globally unique; reject creation when it already exists to avoid overwriting.
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("resource_id", rid);
            List<Map<String, Object>> existing = handler.listRecords(GRANT, filters, 1, 0);
            if (!existing.isEmpty()) {
                throw new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, 409, Map.of("resource_id", rid));
            }
        }
        return writeGrants(new WriteRequest(clusterId, templateId, matchExprs, rid, null, resourceName,
                resourceDesc, grantedBy, enabled, expiresAt, data));
    }

    /**
     * Overwrites an agent resource by {@code resource_id} (the template may be rebound, the id is kept).
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @param matchExprs match expressions (must not be empty)
     * @param refTemplateId new template id, or null/blank to keep the current binding
     * @param resourceName resource name
     * @param resourceDesc resource description (blank clears it)
     * @param grantedBy granting principal
     * @param enabled whether the resource is enabled
     * @param expiresAt optional expiry
     * @param data free-form data
     * @return the grants of the template on the instance after the write
     * @throws IllegalArgumentException when the input is invalid (Python {@code ValueError})
     * @throws NoSuchElementException when the resource does not exist (Python {@code LookupError})
     */
    public List<Map<String, Object>> updateResource(String clusterId, String resourceId, List<?> matchExprs,
            String refTemplateId, String resourceName, String resourceDesc, String grantedBy, boolean enabled,
            OffsetDateTime expiresAt, Map<String, Object> data) {
        String rid = String.valueOf(resourceId).strip();
        if (rid.isEmpty()) {
            throw new IllegalArgumentException("resource_id is required");
        }
        if (matchExprs == null || matchExprs.isEmpty()) {
            throw new IllegalArgumentException("match_exprs must not be empty");
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("resource_id", rid);
        List<Map<String, Object>> existing = handler.listRecords(GRANT, filters, CAP, 0);
        if (existing.isEmpty()) {
            throw new NoSuchElementException("instance agent resource not found: " + rid);
        }
        String oldTemplateId = text(g(existing.get(0), "ref_template_id")).strip();
        String templateId = blankToNull(refTemplateId);
        if (templateId == null) {
            templateId = oldTemplateId;
        }
        if (templateId.isEmpty()) {
            throw new IllegalArgumentException("ref_template_id is required");
        }
        return writeGrants(new WriteRequest(clusterId, templateId, matchExprs, rid, oldTemplateId, resourceName,
                resourceDesc, grantedBy, enabled, expiresAt, data));
    }

    private List<Map<String, Object>> writeGrants(WriteRequest req) {
        String clusterId = req.clusterId();
        String templateId = req.templateId();
        if (!tpl.exists(templateId)) {
            throw new IllegalArgumentException("agent_template not found: " + templateId);
        }
        String normalizedResourceId = blankToNull(req.resourceId());
        Map<String, Object> templateFilters = new LinkedHashMap<>();
        templateFilters.put("cluster_id", clusterId);
        templateFilters.put("ref_template_id", templateId);
        List<Map<String, Object>> beforeTemplateRefs = handler.listRecords(GRANT, templateFilters, CAP, 0);
        Set<String> beforeResourceIds = resourceIdsOf(beforeTemplateRefs);
        boolean wasFirstForTemplate = beforeResourceIds.isEmpty();
        // Updates locate the row by resource_id (template rebinding supported); creation has no existing row.
        List<Map<String, Object>> existing = List.of();
        Map<String, Object> resourceFilters = new LinkedHashMap<>();
        if (normalizedResourceId != null) {
            resourceFilters.put("cluster_id", clusterId);
            resourceFilters.put("resource_id", normalizedResourceId);
            existing = handler.listRecords(GRANT, resourceFilters, CAP, 0);
        }
        String resolvedResourceId = normalizedResourceId != null ? normalizedResourceId : Utils.newUuid4();
        String existingName = existing.isEmpty() ? "" : text(g(existing.get(0), "resource_name")).strip();
        String resolvedName = blankToNull(req.resourceName());
        if (resolvedName == null && !existingName.isEmpty()) {
            resolvedName = existingName;
        }
        // Updates overwrite the whole record: an empty description clears it instead of keeping the old value.
        String resolvedDesc = Utils.stripOptional(req.resourceDesc());
        String oldTemplateId = req.previousTemplateId() == null ? "" : req.previousTemplateId().strip();
        if (oldTemplateId.isEmpty() && !existing.isEmpty()) {
            oldTemplateId = text(g(existing.get(0), "ref_template_id")).strip();
        }

        Object mergedExpr = MatchExpr.mergeMatchExprs(new ArrayList<Object>(req.matchExprs()));
        OffsetDateTime now = OffsetDateTime.now(clock);
        String grantedByNorm = Utils.stripOptional(req.grantedBy());
        Object createdAt = existing.isEmpty() ? null : g(existing.get(0), "created_at");
        if (createdAt == null) {
            createdAt = now;
        }
        Map<String, Object> grantRow = new LinkedHashMap<>();
        grantRow.put("cluster_id", clusterId);
        grantRow.put("resource_id", resolvedResourceId);
        grantRow.put("resource_name", resolvedName);
        grantRow.put("resource_desc", resolvedDesc);
        grantRow.put("ref_template_id", templateId);
        grantRow.put("match_expr", mergedExpr);
        grantRow.put("granted_by", grantedByNorm);
        grantRow.put("expires_at", req.expiresAt());
        grantRow.put("enabled", req.enabled());
        grantRow.put("data", req.data());
        grantRow.put("created_at", createdAt);
        grantRow.put("updated_at", now);

        // Push to the Gateway first and write to the Manager only after it succeeded, so the Manager never holds
        // data the Gateway is missing.
        Map<String, Object> payload = PushAgentTemplateToGateway.buildAgentResourceGatewayPayload(
                resolvedResourceId, templateId, resolvedName, resolvedDesc, mergedExpr, grantedByNorm,
                req.enabled(), Utils.isoDatetime(req.expiresAt()), req.data());
        gatewayPush.syncAgentResourceToGateway(handler, clusterId, resolvedResourceId, templateId,
                wasFirstForTemplate, payload);

        if (normalizedResourceId != null) {
            deleteWhere(GRANT, resourceFilters, "id");
        }
        handler.create(GRANT, grantRow);
        instanceGrants.autoBindFromMatchExpr(handler, clusterId, mergedExpr);
        // Rebinding: unload the old template from the Gateway when nothing references it any more (the current
        // resource is kept). The Manager row is already written, so an unload failure only logs a warning; a 500
        // would make the frontend retry without ever being able to clean up the old template.
        if (!oldTemplateId.isEmpty() && !oldTemplateId.equals(templateId)) {
            unloadOldTemplate(clusterId, resolvedResourceId, oldTemplateId);
        }
        LOG.info("[InstanceResource] instance_agent_resource.write cluster_id={} template_id={} "
                        + "previous_template_id={} resource_id={} n={}", clusterId, templateId,
                oldTemplateId.isEmpty() ? null : oldTemplateId, resolvedResourceId, 1);
        return listGrants(templateId, clusterId);
    }

    private void unloadOldTemplate(String clusterId, String resourceId, String oldTemplateId) {
        try {
            gatewayPush.unloadAgentTemplateIfUnreferenced(handler, clusterId, oldTemplateId, null);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": best-effort cleanup after the Manager write already succeeded.
            LOG.warn("[InstanceResource] unload old agent template failed after rebind "
                            + "cluster_id={} resource_id={} old_template_id={}: {}", clusterId, resourceId,
                    oldTemplateId, exc.toString());
        }
    }

    /**
     * Removes one agent resource from an instance (Gateway first, then the Manager rows).
     *
     * @param clusterId instance id
     * @param resourceId resource id
     * @return false when the id is blank or no row exists
     */
    public boolean removeResource(String clusterId, String resourceId) {
        String rid = String.valueOf(resourceId).strip();
        if (rid.isEmpty()) {
            return false;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("resource_id", rid);
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0);
        if (rows.isEmpty()) {
            return false;
        }
        String refTemplateId = text(g(rows.get(0), "ref_template_id"));
        int remainingAfter = 0;
        if (!refTemplateId.isEmpty()) {
            Map<String, Object> siblingFilters = new LinkedHashMap<>();
            siblingFilters.put("cluster_id", clusterId);
            siblingFilters.put("ref_template_id", refTemplateId);
            List<Map<String, Object>> siblingRows = handler.listRecords(GRANT, siblingFilters, CAP, 0);
            Set<String> remainingIds = resourceIdsOf(siblingRows);
            remainingIds.remove(rid);
            remainingAfter = remainingIds.size();
        }

        gatewayPush.deleteAgentResourceFromGateway(handler, clusterId, rid, refTemplateId, remainingAfter);
        for (Map<String, Object> r : rows) {
            Map<String, Object> pk = new HashMap<>();
            pk.put("id", g(r, "id"));
            handler.delete(GRANT, pk);
        }
        LOG.info("[InstanceResource] instance_agent_resource.remove cluster_id={} resource_id={} rows={}",
                clusterId, rid, rows.size());
        return true;
    }

    /**
     * Removes the grants of a template from an instance, optionally only one resource.
     *
     * @param clusterId instance id
     * @param templateId agent template id
     * @param resourceId optional resource id
     * @return whether any row was removed
     */
    public boolean removeFromInstance(String clusterId, String templateId, String resourceId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("ref_template_id", templateId);
        if (resourceId != null && !resourceId.isEmpty()) {
            filters.put("resource_id", resourceId);
        }
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0);
        Map<String, String> grouped = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String rid = text(g(r, "resource_id")).strip();
            if (!rid.isEmpty()) {
                grouped.put(rid, text(g(r, "ref_template_id")));
            }
        }

        // Count the template's resources before deletion; the Gateway push gets the number left afterwards.
        Map<String, Object> templateFilters = new LinkedHashMap<>();
        templateFilters.put("cluster_id", clusterId);
        templateFilters.put("ref_template_id", templateId);
        List<Map<String, Object>> allForTemplate = handler.listRecords(GRANT, templateFilters, CAP, 0);
        Set<String> allIds = resourceIdsOf(allForTemplate);
        for (Map.Entry<String, String> entry : grouped.entrySet()) {
            String rid = entry.getKey();
            Set<String> remainingIds = new LinkedHashSet<>(allIds);
            remainingIds.remove(rid);
            gatewayPush.deleteAgentResourceFromGateway(handler, clusterId, rid, entry.getValue(),
                    remainingIds.size());
            allIds.remove(rid);
        }

        for (Map<String, Object> r : rows) {
            Map<String, Object> pk = new HashMap<>();
            pk.put("id", g(r, "id"));
            handler.delete(GRANT, pk);
        }
        LOG.info("[InstanceResource] instance_agent_resource.remove_from_instance cluster_id={} template_id={} "
                + "resource_id={} rows={}", clusterId, templateId, resourceId, rows.size());
        return !rows.isEmpty();
    }

    /**
     * Lists the agent resources of an instance with the Python defaults (page 1, page size 20, no filter/sort).
     *
     * @param clusterId instance id
     * @return {@code {"items", "total", "page", "page_size"}}
     */
    public Map<String, Object> listInstanceAgentResources(String clusterId) {
        return listInstanceAgentResources(clusterId, 1, 20, null, null, null, null);
    }

    /**
     * Removes every grant of a template from an instance.
     *
     * @param clusterId instance id
     * @param templateId agent template id
     * @return whether any row was removed
     */
    public boolean removeFromInstance(String clusterId, String templateId) {
        return removeFromInstance(clusterId, templateId, null);
    }

    /**
     * Deletes every grant row of a template (Manager only, no Gateway push).
     *
     * @param templateId agent template id
     */
    public void deleteByTemplate(String templateId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("ref_template_id", templateId);
        deleteWhere(GRANT, filters, "id");
    }

    /**
     * Lists {@code instance_agent_resource} rows of an instance (one row per resource_id, matching the table).
     * {@code template_name} is only used for search and sorting and is not part of the response.
     *
     * @param clusterId instance id
     * @param page page number (clamped to at least 1)
     * @param pageSize page size (clamped to 1..200)
     * @param search optional keyword
     * @param enabled optional enabled filter
     * @param sortBy optional sort field
     * @param sortOrder optional sort direction ({@code asc}/{@code desc})
     * @return {@code {"items", "total", "page", "page_size"}}
     */
    public Map<String, Object> listInstanceAgentResources(String clusterId, int page, int pageSize, String search,
            Boolean enabled, String sortBy, String sortOrder) {
        String requestedSort = sortBy == null ? "" : sortBy.strip().toLowerCase(Locale.ROOT);
        String grantSortField = "template_name".equals(requestedSort) ? "ref_template_id" : requestedSort;
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(grantSortField, sortOrder,
                ALLOWED_GRANT_SORT_FIELDS);
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0, orderBy);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(grantOut(r));
        }

        // template_id -> template_name (search and sort only).
        Map<String, String> tplNameById = new HashMap<>();
        String kw = search == null ? "" : search.strip().toLowerCase(Locale.ROOT);
        boolean needTplNames = !kw.isEmpty() || "template_name".equals(requestedSort);
        if (needTplNames) {
            List<Map<String, Object>> tplRows = handler.listRecords(AGENT_TPL, new HashMap<>(), CAP, 0);
            for (Map<String, Object> r : tplRows) {
                if (truthy(g(r, "template_id"))) {
                    tplNameById.put(text(g(r, "template_id")), text(g(r, "template_name")));
                }
            }
        }

        if (enabled != null) {
            boolean wanted = enabled;
            items.removeIf(x -> truthy(x.getOrDefault("enabled", Boolean.TRUE)) != wanted);
        }

        if (!kw.isEmpty()) {
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> x : items) {
                String tid = text(x.get("ref_template_id"));
                List<String> parts = List.of(
                        text(x.get("resource_id")),
                        text(x.get("resource_name")),
                        text(x.get("resource_desc")),
                        tid,
                        tplNameById.getOrDefault(tid, ""),
                        text(x.get("granted_by")));
                if (parts.stream().anyMatch(s -> s.toLowerCase(Locale.ROOT).contains(kw))) {
                    matched.add(x);
                }
            }
            items = matched;
        }

        boolean reverse = "desc".equals((sortOrder == null ? "asc" : sortOrder).strip().toLowerCase(Locale.ROOT));
        Comparator<Map<String, Object>> comparator;
        if ("template_name".equals(requestedSort)) {
            comparator = Comparator.comparing(
                    x -> tplNameById.getOrDefault(text(x.get("ref_template_id")), "").toLowerCase(Locale.ROOT));
        } else if ("resource_name".equals(requestedSort)) {
            comparator = Comparator.comparing(x -> text(x.get("resource_name")).toLowerCase(Locale.ROOT));
        } else {
            // Keep the database order for every other sort field.
            comparator = null;
        }
        if (comparator != null) {
            // List.sort is stable, like Python's sort with reverse=True.
            items.sort(reverse ? comparator.reversed() : comparator);
        }

        int total = items.size();
        int effectivePage = Math.max(page, 1);
        int effectivePageSize = Math.min(Math.max(pageSize, 1), 200);
        long offset = (long) (effectivePage - 1) * effectivePageSize;
        int from = (int) Math.min(offset, total);
        int to = (int) Math.min(offset + effectivePageSize, total);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", new ArrayList<>(items.subList(from, to)));
        out.put("total", total);
        out.put("page", effectivePage);
        out.put("page_size", effectivePageSize);
        return out;
    }

    private static Set<String> resourceIdsOf(List<Map<String, Object>> rows) {
        Set<String> ids = new LinkedHashSet<>();
        for (Map<String, Object> r : rows) {
            Object value = g(r, "resource_id");
            if (truthy(value)) {
                ids.add(text(value).strip());
            }
        }
        return ids;
    }

    /** Python {@code (value or "").strip() or None}. */
    private static String blankToNull(String value) {
        String stripped = value == null ? "" : value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Port of manager_server/core/instance_resource/instance_agent_resource_service.py (arguments of the private
     * {@code _write_grants}).
     */
    private record WriteRequest(String clusterId, String templateId, List<?> matchExprs, String resourceId,
            String previousTemplateId, String resourceName, String resourceDesc, String grantedBy, boolean enabled,
            OffsetDateTime expiresAt, Map<String, Object> data) {
    }
}
