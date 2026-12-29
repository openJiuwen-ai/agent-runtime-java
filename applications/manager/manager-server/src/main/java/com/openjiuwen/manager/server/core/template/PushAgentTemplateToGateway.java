/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.infrastructure.TemplateRef;
import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/template/push_agent_template_to_gateway.py.
 *
 * <p>When an instance Agent resource changes, orchestrates pushing the agent template, the nested ordinary
 * templates and the resource itself to the Gateway.
 *
 * <p>CRUD pushes of agent templates themselves live in {@link PushTemplateToGateway} ({@code agent_templates}
 * kind). This class only handles the {@code instance_agent_resource} lifecycle and the template push that goes
 * along with a grant.
 *
 * @since 2026-12-18
 */
@Service
public class PushAgentTemplateToGateway {
    private static final Logger LOG = LoggerFactory.getLogger(PushAgentTemplateToGateway.class);

    private static final int LIST_ALL_CAP = 10_000;

    private static final String GRANT = InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName();

    private static final String AGENT_TPL = TemplateModels.AGENT_TEMPLATE_TABLE_DEF.tableName();

    private static final String AGENT_RESOURCE_PATH = "/api/v1/instance-agent-resources";

    private final PushTemplateToGateway templatePush;

    private final Client client;

    /**
     * Creates the service.
     *
     * @param templatePush ordinary/agent template synchronisation with the Gateway
     * @param client Manager-to-Gateway config push client
     */
    public PushAgentTemplateToGateway(PushTemplateToGateway templatePush, Client client) {
        this.templatePush = templatePush;
        this.client = client;
    }

    /** Python {@code getattr(row, key, default)} on a Map-shaped DB row. */
    private static Object g(Map<String, Object> row, String key, Object defaultValue) {
        if (row == null || !row.containsKey(key)) {
            return defaultValue;
        }
        return row.get(key);
    }

    private static Object g(Map<String, Object> row, String key) {
        return g(row, key, null);
    }

    /** Python truthiness for DB/JSON values. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof BigDecimal d) {
            return d.signum() != 0;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        if (value instanceof CharSequence s) {
            return s.length() > 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /** Python {@code str(value or "")}. */
    private static String strOrEmpty(Object value) {
        if (!truthy(value)) {
            return "";
        }
        if (value instanceof Boolean b) {
            return b ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /** Python {@code str(value or "").strip()}. */
    private static String stripped(Object value) {
        return strOrEmpty(value).strip();
    }

    private static Map<String, Object> filters(String clusterId, String key, String value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster_id", clusterId);
        if (key != null) {
            out.put(key, value);
        }
        return out;
    }

    private int countDistinctResourcesForTemplate(DbHandler handler, String clusterId, String templateId) {
        List<Map<String, Object>> rows = handler.listRecords(
                GRANT, filters(clusterId, "ref_template_id", templateId), LIST_ALL_CAP, 0);
        Set<String> ids = new HashSet<>();
        for (Map<String, Object> r : rows) {
            if (truthy(g(r, "resource_id"))) {
                ids.add(stripped(g(r, "resource_id")));
            }
        }
        return ids.size();
    }

    private Map<String, Object> buildAgentResourcePayload(DbHandler handler, String clusterId, String resourceId) {
        String rid = stripped(resourceId);
        if (rid.isEmpty()) {
            throw new IllegalArgumentException("resource_id is required");
        }
        List<Map<String, Object>> rows = handler.listRecords(
                GRANT, filters(clusterId, "resource_id", rid), LIST_ALL_CAP, 0);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("instance agent resource not found: " + rid);
        }
        Map<String, Object> primary = rows.get(0);
        List<Object> exprs = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object expr = g(row, "match_expr");
            if (expr == null || (expr instanceof List<?> l && l.isEmpty()) || "".equals(expr)) {
                continue;
            }
            if (expr instanceof List<?> list) {
                exprs.addAll(list);
            } else {
                exprs.add(expr);
            }
        }
        Object matchExpr;
        if (exprs.isEmpty()) {
            matchExpr = new ArrayList<>();
        } else if (exprs.size() == 1) {
            matchExpr = exprs.get(0);
        } else {
            matchExpr = exprs;
        }
        return buildAgentResourceGatewayPayload(
                rid,
                strOrEmpty(g(primary, "ref_template_id")),
                g(primary, "resource_name"),
                g(primary, "resource_desc"),
                matchExpr,
                g(primary, "granted_by"),
                truthy(g(primary, "enabled", Boolean.TRUE)),
                Utils.isoDatetime(g(primary, "expires_at")),
                g(primary, "data"));
    }

    /**
     * Builds the agent resource payload pushed to the Gateway (no {@code cluster_id}, no timestamps).
     *
     * <p>{@code created_at} / {@code updated_at} are refreshed by the Gateway when it persists the row, so they
     * are not pushed.
     *
     * @param resourceId resource id
     * @param refTemplateId referenced agent template id
     * @param resourceName resource name
     * @param resourceDesc resource description
     * @param matchExpr match expression; {@code null} becomes an empty list
     * @param grantedBy granting user
     * @param enabled enabled flag (Python {@code bool(enabled)}: {@code null} is false)
     * @param expiresAt ISO-8601 expiry or {@code null}
     * @param data free-form data
     * @return the payload in Python key order
     */
    public static Map<String, Object> buildAgentResourceGatewayPayload(
            String resourceId,
            String refTemplateId,
            Object resourceName,
            Object resourceDesc,
            Object matchExpr,
            Object grantedBy,
            Boolean enabled,
            Object expiresAt,
            Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("resource_id", stripped(resourceId));
        out.put("ref_template_id", stripped(refTemplateId));
        out.put("resource_name", resourceName);
        out.put("resource_desc", resourceDesc);
        out.put("match_expr", matchExpr == null ? new ArrayList<>() : matchExpr);
        out.put("granted_by", grantedBy);
        out.put("enabled", Boolean.TRUE.equals(enabled));
        out.put("expires_at", expiresAt);
        out.put("data", data);
        return out;
    }

    /**
     * Same as the full overload with Python defaults ({@code match_expr=None}, {@code granted_by=None},
     * {@code enabled=True}, {@code expires_at=None}, {@code data=None}).
     *
     * @param resourceId resource id
     * @param refTemplateId referenced agent template id
     * @param resourceName resource name
     * @param resourceDesc resource description
     * @return the payload
     */
    public static Map<String, Object> buildAgentResourceGatewayPayload(
            String resourceId, String refTemplateId, Object resourceName, Object resourceDesc) {
        return buildAgentResourceGatewayPayload(resourceId, refTemplateId, resourceName, resourceDesc,
                null, null, Boolean.TRUE, null, null);
    }

    private void upsertAgentResourceOnGateway(String clusterId, Map<String, Object> payload) {
        client.gatewayRequest(clusterId, "POST", AGENT_RESOURCE_PATH, payload);
    }

    private void deleteAgentResourceOnGateway(String clusterId, String resourceId) {
        String rid = stripped(resourceId);
        if (rid.isEmpty()) {
            return;
        }
        client.gatewayRequest(clusterId, "DELETE", AGENT_RESOURCE_PATH + "/" + rid, new LinkedHashMap<>());
    }

    /**
     * Pushes the agent template, its referenced templates and the grant row to the Gateway.
     *
     * <p>Callers should invoke this before persisting to the Manager; {@code resourcePayload} may carry the
     * content about to be written so this does not depend on Manager rows that do not exist yet.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param resourceId resource id
     * @param templateId agent template id
     * @param wasFirstForTemplate whether this is the first resource bound to the template; {@code null} counts
     * @param resourcePayload payload to push; {@code null} or empty builds it from the Manager rows
     * @throws IllegalArgumentException when ids are missing or the agent template does not exist
     */
    public void syncAgentResourceToGateway(
            DbHandler handler,
            String clusterId,
            String resourceId,
            String templateId,
            Boolean wasFirstForTemplate,
            Map<String, Object> resourcePayload) {
        String jid = stripped(clusterId);
        String tid = stripped(templateId);
        String rid = stripped(resourceId);
        if (jid.isEmpty() || tid.isEmpty() || rid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id, template_id and resource_id are required");
        }

        Optional<Map<String, Object>> tplRow = handler.get(AGENT_TPL, Map.of("template_id", tid));
        if (tplRow.isEmpty()) {
            throw new IllegalArgumentException("agent_template not found: " + tid);
        }

        boolean wasFirst;
        if (wasFirstForTemplate == null) {
            wasFirst = resourcePayload != null
                    ? countDistinctResourcesForTemplate(handler, jid, tid) == 0
                    : countDistinctResourcesForTemplate(handler, jid, tid) == 1;
        } else {
            wasFirst = wasFirstForTemplate;
        }

        Object templateRef = TemplateRef.readTemplateRefFromRow(tplRow.get());
        if (wasFirst) {
            templatePush.applySlotPairDelta(
                    handler,
                    jid,
                    PushTemplateToGateway.slotTemplatePairsFromTemplateRef(templateRef),
                    new LinkedHashSet<>());
        } else {
            templatePush.ensureReferencedTemplatesOnGateway(handler, jid, templateRef);
        }

        templatePush.upsertAgentTemplateOnGateway(handler, jid, tid);
        Map<String, Object> payload = resourcePayload != null && !resourcePayload.isEmpty()
                ? resourcePayload
                : buildAgentResourcePayload(handler, jid, rid);
        upsertAgentResourceOnGateway(jid, payload);
        LOG.info("[push_agent_template] synced resource cluster_id={} resource_id={} template_id={}",
                jid, rid, tid);
    }

    /**
     * Same as the full overload with {@code was_first_for_template=None} and {@code resource_payload=None}.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param resourceId resource id
     * @param templateId agent template id
     */
    public void syncAgentResourceToGateway(DbHandler handler, String clusterId, String resourceId,
            String templateId) {
        syncAgentResourceToGateway(handler, clusterId, resourceId, templateId, null, null);
    }

    /**
     * When no resource on the instance references the agent template any more, unloads its slots and deletes
     * the agent template from the Gateway.
     *
     * <p>Does not delete the instance-agent-resource (on rebind the resource still exists, it only switched
     * template). {@code remainingResourcesAfter} is the remaining reference count known by the caller;
     * {@code null} counts it now.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param templateId agent template id
     * @param remainingResourcesAfter remaining reference count, or {@code null} to count
     */
    public void unloadAgentTemplateIfUnreferenced(
            DbHandler handler,
            String clusterId,
            String templateId,
            Integer remainingResourcesAfter) {
        String jid = stripped(clusterId);
        String tid = stripped(templateId);
        if (jid.isEmpty() || tid.isEmpty()) {
            return;
        }

        int remaining;
        if (remainingResourcesAfter == null) {
            remaining = countDistinctResourcesForTemplate(handler, jid, tid);
        } else {
            remaining = Math.max(0, remainingResourcesAfter);
        }
        if (remaining > 0) {
            LOG.info("[push_agent_template] template still referenced cluster_id={} template_id={} by {} resource(s)",
                    jid, tid, remaining);
            return;
        }

        // Cleanup is best-effort: on rebind this is often called after the Manager write. A Gateway failure/404
        // must not turn the rebind API into a 500, otherwise the old template lingers and a retry can no longer
        // unload it.
        try {
            Optional<Map<String, Object>> tplRow = handler.get(AGENT_TPL, Map.of("template_id", tid));
            if (tplRow.isPresent()) {
                templatePush.applySlotPairDelta(
                        handler,
                        jid,
                        new LinkedHashSet<>(),
                        PushTemplateToGateway.slotTemplatePairsFromTemplateRef(
                                TemplateRef.readTemplateRefFromRow(tplRow.get())));
            }
            templatePush.deleteAgentTemplateOnGateway(jid, tid);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception" (noqa: BLE001): best-effort boundary, the failure is logged.
            String detail = exc.getMessage() == null ? exc.toString() : exc.getMessage();
            if (detail.contains("status=404") || detail.toLowerCase(Locale.ROOT).contains("not found")) {
                LOG.info("[push_agent_template] unload skipped (already absent) cluster_id={} template_id={} "
                        + "detail={}", jid, tid, detail);
                return;
            }
            LOG.warn("[push_agent_template] unload failed (best-effort) cluster_id={} template_id={}: {}",
                    jid, tid, detail);
            return;
        }
        LOG.info("[push_agent_template] unloaded unused agent_template cluster_id={} template_id={}", jid, tid);
    }

    /**
     * Same as the full overload with {@code remaining_resources_after=None}.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param templateId agent template id
     */
    public void unloadAgentTemplateIfUnreferenced(DbHandler handler, String clusterId, String templateId) {
        unloadAgentTemplateIfUnreferenced(handler, clusterId, templateId, null);
    }

    /**
     * Removes the grant from the Gateway and, when needed, cleans up the agent template and its referenced
     * templates.
     *
     * <p>Callers should invoke this before deleting from the Manager. If the rows are not deleted yet, pass
     * {@code remainingResourcesAfter}, the count that will remain after the delete (excluding this resource).
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param resourceId resource id
     * @param refTemplateId referenced agent template id
     * @param remainingResourcesAfter remaining reference count, or {@code null} to count
     */
    public void deleteAgentResourceFromGateway(
            DbHandler handler,
            String clusterId,
            String resourceId,
            String refTemplateId,
            Integer remainingResourcesAfter) {
        String jid = stripped(clusterId);
        String rid = stripped(resourceId);
        String tid = stripped(refTemplateId);
        if (jid.isEmpty() || rid.isEmpty()) {
            return;
        }

        deleteAgentResourceOnGateway(jid, rid);
        LOG.info("[push_agent_template] resource removed cluster_id={} resource_id={} template_id={}",
                jid, rid, tid.isEmpty() ? "-" : tid);
        unloadAgentTemplateIfUnreferenced(handler, jid, tid, remainingResourcesAfter);
    }

    /**
     * Same as the full overload with {@code remaining_resources_after=None}.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @param resourceId resource id
     * @param refTemplateId referenced agent template id
     */
    public void deleteAgentResourceFromGateway(DbHandler handler, String clusterId, String resourceId,
            String refTemplateId) {
        deleteAgentResourceFromGateway(handler, clusterId, resourceId, refTemplateId, null);
    }

    /**
     * After Gateway registration: bulk-syncs every Agent resource of the instance and the related templates.
     *
     * <p>Nested ordinary templates are usually already pushed by
     * {@link PushTemplateToGateway#syncReferencedTemplatesToGateway}; this still ensures them and upserts the
     * agent templates so it can be called on its own.
     *
     * @param handler DB handler
     * @param clusterId Gateway cluster id
     * @return {@code {"success_flag", "result": {"agent_templates", "agent_resources", ["failed"]}, "transport"}}
     * @throws IllegalArgumentException when {@code clusterId} is blank
     */
    public Map<String, Object> pushAgentResourcesSyncToGateway(DbHandler handler, String clusterId) {
        String jid = stripped(clusterId);
        if (jid.isEmpty()) {
            throw new IllegalArgumentException("cluster_id is required");
        }

        List<Map<String, Object>> rows = handler.listRecords(GRANT, filters(jid, null, null), LIST_ALL_CAP, 0);
        List<String> resourceIds = new ArrayList<>();
        Set<String> seenResources = new HashSet<>();
        Set<String> templateIds = new TreeSet<>();
        Map<String, Set<String>> resourceTemplates = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String rid = stripped(g(row, "resource_id"));
            String tid = stripped(g(row, "ref_template_id"));
            if (!tid.isEmpty()) {
                templateIds.add(tid);
            }
            if (!rid.isEmpty() && seenResources.add(rid)) {
                resourceIds.add(rid);
            }
            if (!rid.isEmpty() && !tid.isEmpty()) {
                // One resource may be granted several agent templates: track them as a set, the failure check
                // must not look at a single row only.
                resourceTemplates.computeIfAbsent(rid, k -> new LinkedHashSet<>()).add(tid);
            }
        }

        int syncedTemplates = 0;
        Map<String, Object> failedTemplates = new LinkedHashMap<>();
        for (String tid : templateIds) {
            Optional<Map<String, Object>> tplRow = handler.get(AGENT_TPL, Map.of("template_id", tid));
            if (tplRow.isEmpty()) {
                // Template row missing: record it as failed and skip the resources referencing it, so the Gateway
                // never holds dangling references.
                failedTemplates.put(tid, "agent template row not found");
                continue;
            }
            try {
                templatePush.ensureReferencedTemplatesOnGateway(
                        handler, jid, TemplateRef.readTemplateRefFromRow(tplRow.get()));
                templatePush.upsertAgentTemplateOnGateway(handler, jid, tid);
            } catch (IllegalArgumentException exc) {
                // A single template whose dependencies cannot be resolved is logged and skipped without blocking
                // the other agent resources of this batch; the failure detail goes into the result so a Gateway
                // missing templates is not reported as success.
                LOG.warn("[push_agent_template] skip agent template {} on bulk sync: {}", tid, exc.getMessage());
                failedTemplates.put(tid, exc.getMessage());
                continue;
            }
            syncedTemplates += 1;
        }

        int syncedResources = 0;
        for (String rid : resourceIds) {
            List<String> failedRef = new ArrayList<>(new TreeSet<>(
                    resourceTemplates.getOrDefault(rid, Set.of()).stream()
                            .filter(failedTemplates::containsKey)
                            .toList()));
            if (!failedRef.isEmpty()) {
                // Any referenced agent template failed to push: skip the resource too, so the Gateway never holds
                // dangling references.
                LOG.warn("[push_agent_template] skip agent resource {}: template(s) {} failed to sync",
                        rid, String.join(", ", failedRef));
                continue;
            }
            Map<String, Object> payload = buildAgentResourcePayload(handler, jid, rid);
            upsertAgentResourceOnGateway(jid, payload);
            syncedResources += 1;
        }

        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("agent_templates", syncedTemplates);
        inner.put("agent_resources", syncedResources);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success_flag", Boolean.TRUE);
        result.put("result", inner);
        result.put("transport", "http");
        if (!failedTemplates.isEmpty()) {
            result.put("success_flag", Boolean.FALSE);
            inner.put("failed", failedTemplates);
        }
        return result;
    }
}
