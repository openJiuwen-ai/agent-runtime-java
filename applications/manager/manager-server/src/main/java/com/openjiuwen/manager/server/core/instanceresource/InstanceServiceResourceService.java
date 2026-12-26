/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instanceresource;

import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.ALLOWED_GRANT_SORT_FIELDS;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.CAP;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.DEFAULT_GRANT_ORDER_BY;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.GRANT;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.SVC_TPL;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.g;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.intOrZero;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.strOrEmpty;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.strippedField;
import static com.openjiuwen.manager.server.core.instanceresource.InstanceServiceResourceServiceModule.truthy;

import com.openjiuwen.manager.server.core.instanceaccess.InstanceGrantServiceModule;
import com.openjiuwen.manager.server.core.template.PushTemplateToRuntime;
import com.openjiuwen.manager.server.core.template.ServiceConfigTemplateService;
import com.openjiuwen.manager.server.infrastructure.Common;
import com.openjiuwen.manager.server.infrastructure.MatchExpr;
import com.openjiuwen.manager.server.infrastructure.ResourceId;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.infrastructure.errors.AppError;
import com.openjiuwen.manager.server.infrastructure.errors.ErrorCodes;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Port of manager_server/core/instance_resource/instance_service_resource_service.py.
 *
 * <p>Instance service resource grants ({@code instance_service_resource}); granting is instantiation. Every write
 * first syncs the target state to the instance's Runtime and only then persists it in the Manager DB and the
 * template reference index.
 *
 * <p>Python {@code ValueError} maps to {@link IllegalArgumentException} and {@code LookupError} to
 * {@link NoSuchElementException}; callers (the routers) map them to HTTP errors.
 *
 * @since 2026-12-18
 */
@Service
public class InstanceServiceResourceService {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceServiceResourceService.class);

    private final DbHandler handler;

    private final ServiceConfigTemplateService tpl;

    private final RuntimeConfigSync runtimeConfigSync;

    private final InstanceGrantServiceModule instanceGrants;

    private final PushTemplateToRuntime pushTemplateToRuntime;

    private final Clock clock;

    /**
     * Creates the service.
     *
     * @param handler DB handler
     * @param tpl service config template service (Python {@code ServiceConfigTemplateService(handler)})
     * @param runtimeConfigSync Runtime config projection sync
     * @param instanceGrants instance access grants ({@code auto_bind_from_match_expr})
     * @param pushTemplateToRuntime template reference index on the Runtime side
     * @param clockProvider optional clock; defaults to UTC system clock
     */
    public InstanceServiceResourceService(DbHandler handler, ServiceConfigTemplateService tpl,
            RuntimeConfigSync runtimeConfigSync, InstanceGrantServiceModule instanceGrants,
            PushTemplateToRuntime pushTemplateToRuntime, ObjectProvider<Clock> clockProvider) {
        this.handler = handler;
        this.tpl = tpl;
        this.runtimeConfigSync = runtimeConfigSync;
        this.instanceGrants = instanceGrants;
        this.pushTemplateToRuntime = pushTemplateToRuntime;
        this.clock = clockProvider.getIfAvailable(Clock::systemUTC);
    }

    /**
     * Lists the grants that reference a template, optionally restricted to one cluster.
     *
     * @param templateId service config template id
     * @param clusterId cluster id or null for all clusters
     * @return grant dicts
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
            out.add(InstanceServiceResourceServiceModule.grantOut(r));
        }
        return out;
    }

    /**
     * Lists every grant that references a template.
     *
     * @param templateId service config template id
     * @return grant dicts
     */
    public List<Map<String, Object>> listGrants(String templateId) {
        return listGrants(templateId, null);
    }

    /**
     * Creates a service resource on an instance (granting is instantiation).
     *
     * @param clusterId cluster id
     * @param templateId referenced service config template id
     * @param matchExprs match expressions (must not be empty)
     * @param resourceId optional globally unique resource id; generated when blank
     * @param resourceName resource name
     * @param resourceDesc resource description
     * @param priority priority (unique among enabled grants of the cluster)
     * @param grantedBy granting user
     * @param enabled whether the grant is enabled
     * @param expiresAt optional expiry time
     * @param data optional free-form data
     * @return the grants of the template on this cluster after the write
     * @throws IllegalArgumentException when the input is invalid or the Runtime sync fails
     * @throws AppError {@code resource_id_invalid} (400) or {@code resource_id_already_exists} (409)
     */
    public List<Map<String, Object>> createResource(String clusterId, String templateId, List<?> matchExprs,
            String resourceId, String resourceName, String resourceDesc, int priority, String grantedBy,
            boolean enabled, OffsetDateTime expiresAt, Map<String, Object> data) {
        if (matchExprs == null || matchExprs.isEmpty()) {
            throw new IllegalArgumentException("match_exprs must not be empty");
        }
        String rid = blankToNull(resourceId);
        if (rid != null) {
            if (!ResourceId.isValidResourceId(rid)) {
                throw new AppError(ErrorCodes.RESOURCE_ID_INVALID, 400, Map.of("resource_id", rid));
            }
            // resource_id is globally unique; reject creation when it already exists to avoid an accidental overwrite
            List<Map<String, Object>> existing = handler.listRecords(GRANT, Map.of("resource_id", rid), 1, 0);
            if (!existing.isEmpty()) {
                throw new AppError(ErrorCodes.RESOURCE_ID_ALREADY_EXISTS, 409, Map.of("resource_id", rid));
            }
        }
        return writeGrants(new WriteRequest(clusterId, templateId, matchExprs, rid, null, resourceName,
                resourceDesc, priority, grantedBy, enabled, expiresAt, data));
    }

    /**
     * Updates (fully overwrites) a service resource of an instance, optionally rebinding it to another template.
     *
     * @param clusterId cluster id
     * @param resourceId resource id
     * @param matchExprs match expressions (must not be empty)
     * @param refTemplateId new template id, blank keeps the current one
     * @param resourceName resource name, blank keeps the current one
     * @param resourceDesc resource description (blank clears it)
     * @param priority priority
     * @param grantedBy granting user
     * @param enabled whether the grant is enabled
     * @param expiresAt optional expiry time
     * @param data optional free-form data
     * @return the grants of the (new) template on this cluster after the write
     * @throws IllegalArgumentException when the input is invalid or the Runtime sync fails
     * @throws NoSuchElementException when the resource does not exist (Python {@code LookupError})
     */
    public List<Map<String, Object>> updateResource(String clusterId, String resourceId, List<?> matchExprs,
            String refTemplateId, String resourceName, String resourceDesc, int priority, String grantedBy,
            boolean enabled, OffsetDateTime expiresAt, Map<String, Object> data) {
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
            throw new NoSuchElementException("instance service resource not found: " + rid);
        }
        String oldTemplateId = strippedField(existing.get(0), "ref_template_id");
        String templateId = blankToNull(refTemplateId);
        if (templateId == null) {
            templateId = oldTemplateId;
        }
        if (templateId.isEmpty()) {
            throw new IllegalArgumentException("ref_template_id is required");
        }
        return writeGrants(new WriteRequest(clusterId, templateId, matchExprs, rid, oldTemplateId, resourceName,
                resourceDesc, priority, grantedBy, enabled, expiresAt, data));
    }

    private List<Map<String, Object>> listInstanceRows(String clusterId) {
        return handler.listRecords(GRANT, Map.of("cluster_id", clusterId), CAP, 0);
    }

    /**
     * Within one cluster the priority of enabled runtime grants must be unique. Disabled rows are not checked.
     */
    private void assertUniqueEnabledPriority(String clusterId, int priority, boolean enabled,
            String excludeResourceId) {
        if (!enabled) {
            return;
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("enabled", Boolean.TRUE);
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0);
        for (Map<String, Object> row : rows) {
            String rid = strippedField(row, "resource_id");
            if (excludeResourceId != null && !excludeResourceId.isEmpty() && rid.equals(excludeResourceId)) {
                continue;
            }
            if (intOrZero(g(row, "priority", 0)) == priority) {
                throw new IllegalArgumentException("priority already used by an enabled policy in this cluster");
            }
        }
    }

    private static List<Map<String, Object>> projectUpsert(List<Map<String, Object>> current, String resourceId,
            Map<String, Object> newRow) {
        List<Map<String, Object>> kept = projectWithout(current, resourceId);
        kept.add(newRow);
        return kept;
    }

    private static List<Map<String, Object>> projectWithout(List<Map<String, Object>> current, String resourceId) {
        String rid = String.valueOf(resourceId).strip();
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map<String, Object> row : current) {
            if (!strippedField(row, "resource_id").equals(rid)) {
                kept.add(row);
            }
        }
        return kept;
    }

    private List<Map<String, Object>> writeGrants(WriteRequest req) {
        String clusterId = req.clusterId();
        String templateId = req.templateId();
        if (tpl.get(templateId).isEmpty()) {
            throw new IllegalArgumentException("service_config_template not found: " + templateId);
        }
        String normalizedResourceId = blankToNull(req.resourceId());
        // Updates are located by resource_id (supports rebinding to another template)
        List<Map<String, Object>> existing = new ArrayList<>();
        if (normalizedResourceId != null) {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("cluster_id", clusterId);
            filters.put("resource_id", normalizedResourceId);
            existing = handler.listRecords(GRANT, filters, CAP, 0);
        }
        Map<String, Object> first = existing.isEmpty() ? null : existing.get(0);
        String resolvedResourceId = normalizedResourceId != null ? normalizedResourceId : Utils.newUuid4();
        String existingName = first != null ? strippedField(first, "resource_name") : "";
        String resolvedName = blankToNull(req.resourceName());
        if (resolvedName == null) {
            resolvedName = existingName.isEmpty() ? null : existingName;
        }
        // An update is a full overwrite: an empty description clears it and no longer falls back to the old value
        String resolvedDesc = Utils.stripOptional(req.resourceDesc());
        if (resolvedName == null) {
            throw new IllegalArgumentException("resource_name is required");
        }
        String oldTemplateId = req.previousTemplateId() == null ? "" : req.previousTemplateId().strip();
        if (oldTemplateId.isEmpty() && first != null) {
            oldTemplateId = strippedField(first, "ref_template_id");
        }

        assertUniqueEnabledPriority(clusterId, req.priority(), req.enabled(),
                normalizedResourceId != null ? resolvedResourceId : null);

        Object mergedExpr = MatchExpr.mergeMatchExprs(new ArrayList<Object>(req.matchExprs()));
        OffsetDateTime now = OffsetDateTime.now(clock);
        String grantedByNorm = Utils.stripOptional(req.grantedBy());
        Object createdAt = first != null ? g(first, "created_at") : null;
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
        grantRow.put("priority", req.priority());
        grantRow.put("granted_by", grantedByNorm);
        grantRow.put("expires_at", req.expiresAt());
        grantRow.put("enabled", req.enabled());
        grantRow.put("data", req.data());
        grantRow.put("created_at", createdAt);
        grantRow.put("updated_at", now);

        // Sync the Runtime first (target state); only on success write the Manager DB / reference index
        List<Map<String, Object>> current = listInstanceRows(clusterId);
        Set<String> beforeResourceIds = new HashSet<>();
        for (Map<String, Object> r : current) {
            if (!strippedField(r, "ref_template_id").equals(templateId)) {
                continue;
            }
            String rid = strippedField(r, "resource_id");
            if (!rid.isEmpty()) {
                beforeResourceIds.add(rid);
            }
        }
        boolean isNewForTemplate = !beforeResourceIds.contains(resolvedResourceId);
        List<Map<String, Object>> projected = projectUpsert(current, resolvedResourceId, grantRow);
        syncRuntime(clusterId, projected);

        if (normalizedResourceId != null) {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("cluster_id", clusterId);
            filters.put("resource_id", normalizedResourceId);
            InstanceServiceResourceServiceModule.deleteWhere(handler, GRANT, filters, "id");
        }
        handler.create(GRANT, grantRow);
        instanceGrants.autoBindFromMatchExpr(clusterId, mergedExpr);
        if (isNewForTemplate) {
            pushTemplateToRuntime.recordServiceTemplateRefOnRuntime(clusterId, templateId);
        }
        // Rebinding: unrecord only when no other resource of this instance still references the old template,
        // so rebinding R1 while R1/R2 both use tpl-old does not drop the index entry R2 still needs.
        if (!oldTemplateId.isEmpty() && !oldTemplateId.equals(templateId)) {
            Map<String, Object> filters = new LinkedHashMap<>();
            filters.put("cluster_id", clusterId);
            filters.put("ref_template_id", oldTemplateId);
            List<Map<String, Object>> remaining = handler.listRecords(GRANT, filters, CAP, 0);
            if (!isStillReferenced(remaining, resolvedResourceId)) {
                pushTemplateToRuntime.unrecordServiceTemplateRefOnRuntime(clusterId, oldTemplateId);
            }
        }
        LOG.info("[InstanceResource] instance_service_resource.write cluster_id={} template_id={} "
                + "previous_template_id={} resource_id={} n={}", clusterId, templateId,
                oldTemplateId.isEmpty() ? null : oldTemplateId, resolvedResourceId, 1);
        return listGrants(templateId, clusterId);
    }

    /**
     * Removes a service resource from an instance.
     *
     * @param clusterId cluster id
     * @param resourceId resource id
     * @return whether a resource was removed
     * @throws IllegalArgumentException when the Runtime sync fails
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

        List<Map<String, Object>> current = listInstanceRows(clusterId);
        List<Map<String, Object>> projected = projectWithout(current, rid);
        String refTemplateId = strippedField(rows.get(0), "ref_template_id");
        syncRuntime(clusterId, projected);

        for (Map<String, Object> r : rows) {
            deleteById(r);
        }
        if (!refTemplateId.isEmpty()) {
            Map<String, Object> siblingFilters = new LinkedHashMap<>();
            siblingFilters.put("cluster_id", clusterId);
            siblingFilters.put("ref_template_id", refTemplateId);
            List<Map<String, Object>> siblings = handler.listRecords(GRANT, siblingFilters, CAP, 0);
            if (!isStillReferenced(siblings, rid)) {
                pushTemplateToRuntime.unrecordServiceTemplateRefOnRuntime(clusterId, refTemplateId);
            }
        }
        LOG.info("[InstanceResource] instance_service_resource.remove cluster_id={} resource_id={} rows={}",
                clusterId, rid, rows.size());
        return true;
    }

    /**
     * Removes the service resources of an instance that reference a template (optionally only one resource).
     *
     * @param clusterId cluster id
     * @param templateId template id
     * @param resourceId optional resource id restriction
     * @return whether anything was removed
     * @throws IllegalArgumentException when the Runtime sync fails
     */
    public boolean removeFromInstance(String clusterId, String templateId, String resourceId) {
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("cluster_id", clusterId);
        filters.put("ref_template_id", templateId);
        if (resourceId != null && !resourceId.isEmpty()) {
            filters.put("resource_id", resourceId);
        }
        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters, CAP, 0);
        if (rows.isEmpty()) {
            return false;
        }

        Set<String> removeIds = new HashSet<>();
        // Each resource contributes one index entry for its ref_template_id; dedupe by (resource, template)
        // before decrementing. Iteration order matches Python sorted() over the (resource, template) tuples.
        TreeMap<String, TreeSet<String>> unrecordPairs = new TreeMap<>();
        for (Map<String, Object> r : rows) {
            if (truthy(g(r, "resource_id"))) {
                removeIds.add(strippedField(r, "resource_id"));
                if (truthy(g(r, "ref_template_id"))) {
                    unrecordPairs.computeIfAbsent(strippedField(r, "resource_id"), k -> new TreeSet<>())
                            .add(strippedField(r, "ref_template_id"));
                }
            }
        }
        List<Map<String, Object>> current = listInstanceRows(clusterId);
        List<Map<String, Object>> projected = new ArrayList<>();
        for (Map<String, Object> row : current) {
            if (!removeIds.contains(strippedField(row, "resource_id"))) {
                projected.add(row);
            }
        }
        syncRuntime(clusterId, projected);

        for (Map<String, Object> r : rows) {
            deleteById(r);
        }
        for (TreeSet<String> tids : unrecordPairs.values()) {
            for (String tid : tids) {
                pushTemplateToRuntime.unrecordServiceTemplateRefOnRuntime(clusterId, tid);
            }
        }
        LOG.info("[InstanceResource] instance_service_resource.remove_from_instance cluster_id={} template_id={} "
                + "resource_id={} rows={}", clusterId, templateId, resourceId, rows.size());
        return true;
    }

    /**
     * Removes every service resource of every instance that references a template.
     *
     * @param clusterId cluster id
     * @param templateId template id
     * @return whether anything was removed
     */
    public boolean removeFromInstance(String clusterId, String templateId) {
        return removeFromInstance(clusterId, templateId, null);
    }

    /**
     * Deletes every grant that references a template (no Runtime sync).
     *
     * @param templateId template id
     */
    public void deleteByTemplate(String templateId) {
        InstanceServiceResourceServiceModule.deleteWhere(handler, GRANT, Map.of("ref_template_id", templateId),
                "id");
    }

    /**
     * Lists the {@code instance_service_resource} rows of an instance (one row per resource_id, aligned with the
     * table). {@code template_name} is only used for search / sort and is not written into the response body.
     *
     * @param clusterId cluster id
     * @param page page number (1-based, clamped to at least 1)
     * @param pageSize page size (clamped to 1..200)
     * @param search optional keyword
     * @param enabled optional enabled filter
     * @param sortBy optional sort field
     * @param sortOrder optional sort order ({@code asc}/{@code desc})
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listInstanceResources(String clusterId, int page, int pageSize, String search,
            Boolean enabled, String sortBy, String sortOrder) {
        String requestedSort = (sortBy == null ? "" : sortBy).strip().toLowerCase(Locale.ROOT);
        String grantSortField = "template_name".equals(requestedSort) ? "ref_template_id" : requestedSort;
        List<Map.Entry<String, Boolean>> orderBy = Common.resolveOrderBy(grantSortField, sortOrder,
                ALLOWED_GRANT_SORT_FIELDS, DEFAULT_GRANT_ORDER_BY);
        List<Map<String, Object>> rows = handler.listRecords(GRANT, Map.of("cluster_id", clusterId), CAP, 0,
                orderBy);
        List<Map<String, Object>> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(InstanceServiceResourceServiceModule.grantOut(r));
        }

        String kw = (search == null ? "" : search).strip().toLowerCase(Locale.ROOT);
        Map<String, String> tplNameById = new LinkedHashMap<>();
        boolean needTplNames = !kw.isEmpty() || "template_name".equals(requestedSort);
        if (needTplNames) {
            List<Map<String, Object>> tplRows = handler.listRecords(SVC_TPL, Map.of(), CAP, 0);
            for (Map<String, Object> r : tplRows) {
                if (truthy(g(r, "template_id"))) {
                    tplNameById.put(strOrEmpty(g(r, "template_id")), strOrEmpty(g(r, "template_name")));
                }
            }
        }

        if (enabled != null) {
            List<Map<String, Object>> filtered = new ArrayList<>();
            for (Map<String, Object> x : items) {
                if (truthy(x.getOrDefault("enabled", Boolean.TRUE)) == enabled) {
                    filtered.add(x);
                }
            }
            items = filtered;
        }

        if (!kw.isEmpty()) {
            List<Map<String, Object>> matched = new ArrayList<>();
            for (Map<String, Object> x : items) {
                String tid = strOrEmpty(x.get("ref_template_id"));
                List<String> parts = List.of(
                        strOrEmpty(x.get("resource_id")),
                        strOrEmpty(x.get("resource_name")),
                        strOrEmpty(x.get("resource_desc")),
                        tid,
                        tplNameById.getOrDefault(tid, ""),
                        strOrEmpty(x.get("granted_by")),
                        strOrEmpty(x.get("priority")));
                for (String s : parts) {
                    if (s.toLowerCase(Locale.ROOT).contains(kw)) {
                        matched.add(x);
                        break;
                    }
                }
            }
            items = matched;
        }

        boolean descending = "desc".equals((sortOrder == null ? "asc" : sortOrder).strip().toLowerCase(Locale.ROOT));
        Comparator<Map<String, Object>> byResourceId = Comparator.comparing(x -> strOrEmpty(x.get("resource_id")));
        if ("template_name".equals(requestedSort)) {
            Comparator<Map<String, Object>> cmp = Comparator.<Map<String, Object>, String>comparing(
                    x -> tplNameById.getOrDefault(strOrEmpty(x.get("ref_template_id")), "")
                            .toLowerCase(Locale.ROOT))
                    .thenComparing(byResourceId);
            items.sort(descending ? cmp.reversed() : cmp);
        } else if ("priority".equals(requestedSort) || requestedSort.isEmpty()) {
            boolean reverse = "priority".equals(requestedSort) && descending;
            Comparator<Map<String, Object>> cmp = Comparator.<Map<String, Object>>comparingInt(
                    x -> intOrZero(x.get("priority")))
                    .thenComparing(byResourceId);
            items.sort(reverse ? cmp.reversed() : cmp);
        } else if ("resource_name".equals(requestedSort)) {
            Comparator<Map<String, Object>> cmp = Comparator.<Map<String, Object>, String>comparing(
                    x -> strOrEmpty(x.get("resource_name")).toLowerCase(Locale.ROOT))
                    .thenComparing(byResourceId);
            items.sort(descending ? cmp.reversed() : cmp);
        } else {
            // Other sort fields keep the DB order produced by resolve_order_by.
            LOG.debug("[InstanceResource] keep DB order for sort_by={}", requestedSort);
        }

        int total = items.size();
        int resolvedPage = Math.max(page, 1);
        int resolvedPageSize = Math.min(Math.max(pageSize, 1), 200);
        long offset = (long) (resolvedPage - 1) * resolvedPageSize;
        List<Map<String, Object>> pageItems;
        if (offset >= total) {
            pageItems = new ArrayList<>();
        } else {
            int from = (int) offset;
            int to = (int) Math.min(offset + resolvedPageSize, total);
            pageItems = new ArrayList<>(items.subList(from, to));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", pageItems);
        out.put("total", total);
        out.put("page", resolvedPage);
        out.put("page_size", resolvedPageSize);
        return out;
    }

    /**
     * Lists the first page (20 items) of an instance's service resources in default order.
     *
     * @param clusterId cluster id
     * @return {@code {items, total, page, page_size}}
     */
    public Map<String, Object> listInstanceResources(String clusterId) {
        return listInstanceResources(clusterId, 1, 20, null, null, null, null);
    }

    private void syncRuntime(String clusterId, List<Map<String, Object>> projected) {
        try {
            runtimeConfigSync.syncRuntimeConfig(handler, clusterId, projected, null, null);
        } catch (Exception exc) {
            // Mirrors Python "except Exception": any sync failure (HTTP, validation AppError, ...) is rewrapped
            // as ValueError so the Manager DB is left untouched and the router maps it to a write error.
            String detail = exc.getMessage() == null ? "" : exc.getMessage();
            throw new IllegalArgumentException("failed to sync to runtime: " + detail, exc);
        }
    }

    private void deleteById(Map<String, Object> row) {
        Map<String, Object> pk = new LinkedHashMap<>();
        pk.put("id", g(row, "id"));
        handler.delete(GRANT, pk);
    }

    private static boolean isStillReferenced(List<Map<String, Object>> rows, String excludedResourceId) {
        for (Map<String, Object> r : rows) {
            String rid = strippedField(r, "resource_id");
            if (!rid.isEmpty() && !rid.equals(excludedResourceId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Python {@code (value or "").strip() or None}.
     */
    private static String blankToNull(String value) {
        String stripped = value == null ? "" : value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    /**
     * Arguments of Python {@code _write_grants} (keyword-only parameters).
     */
    private record WriteRequest(String clusterId, String templateId, List<?> matchExprs, String resourceId,
            String previousTemplateId, String resourceName, String resourceDesc, int priority, String grantedBy,
            boolean enabled, OffsetDateTime expiresAt, Map<String, Object> data) {
    }
}
