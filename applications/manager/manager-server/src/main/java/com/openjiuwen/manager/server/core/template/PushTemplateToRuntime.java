/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.JidTemplateRefModels;
import com.openjiuwen.manager.server.models.TemplateModels;
import com.openjiuwen.manager.server.schemas.TemplateSlotSchemas;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of manager_server/core/template/push_template_to_runtime.py.
 *
 * <p>Syncs service configuration templates to the Agent Runtime according to which instance service resources
 * reference them. Symmetric to {@code push_template_to_gateway}: the reference index reuses
 * {@code jid_template_ref}, with {@code slot=service_config} to tell it apart from the gateway template slots.
 *
 * <p>The Runtime side currently only offers a full {@code config_sync} ({@code {containers, templates, scopes}}),
 * so a template update means re-pushing the full projection to every instance that references the template.
 *
 * @since 2026-12-18
 */
@Component
public class PushTemplateToRuntime {
    /** Python {@code SERVICE_CONFIG_TEMPLATES_KIND}. */
    public static final String SERVICE_CONFIG_TEMPLATES_KIND = "service_config_templates";

    /** Python re-export {@code SERVICE_CONFIG_SLOT}. */
    public static final String SERVICE_CONFIG_SLOT = TemplateSlotSchemas.SERVICE_CONFIG_SLOT;

    private static final Logger LOG = LoggerFactory.getLogger(PushTemplateToRuntime.class);

    private static final int LIST_ALL_CAP = 10_000;
    private static final String GRANT = InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName();
    private static final String SVC_TPL = TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF.tableName();
    private static final String JID_TEMPLATE_REF = JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF.tableName();
    private static final String INSTANCE_TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    private final DbHandler handler;
    private final ObjectProvider<PushTemplateToGateway> pushTemplateToGateway;
    private final ObjectProvider<RuntimeConfigSync> runtimeConfigSync;

    /**
     * Creates the component.
     *
     * @param handler database handler
     * @param pushTemplateToGateway gateway push helper (lazy: the modules import each other)
     * @param runtimeConfigSync runtime full-sync helper (lazy: it imports the template modules)
     */
    public PushTemplateToRuntime(DbHandler handler, ObjectProvider<PushTemplateToGateway> pushTemplateToGateway,
            ObjectProvider<RuntimeConfigSync> runtimeConfigSync) {
        this.handler = handler;
        this.pushTemplateToGateway = pushTemplateToGateway;
        this.runtimeConfigSync = runtimeConfigSync;
    }

    /**
     * Python {@code service_config_slot_pair}: the (slot, template id) pair of a service configuration template.
     *
     * @param templateId template id
     * @return {@code (service_config, template_id.strip())}
     */
    public static Map.Entry<String, String> serviceConfigSlotPair(String templateId) {
        return Map.entry(TemplateSlotSchemas.SERVICE_CONFIG_SLOT, strip(templateId));
    }

    private static String strip(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static Set<String> collectNonemptyClusterIds(List<Map<String, Object>> rows) {
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> row : rows) {
            String jid = strip(row.get("cluster_id"));
            if (!jid.isEmpty()) {
                out.add(jid);
            }
        }
        return out;
    }

    /**
     * Finds every {@code cluster_id} that references the given service configuration template (the index first,
     * falling back to a scan of the grant table).
     *
     * @param handler database handler
     * @param templateId template id
     * @return referencing cluster ids
     */
    public Set<String> collectClusterIdsForServiceTemplate(DbHandler handler, String templateId) {
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return new TreeSet<>();
        }
        Map<String, Object> indexFilter = new LinkedHashMap<>();
        indexFilter.put("template_id", tid);
        indexFilter.put("slot", TemplateSlotSchemas.SERVICE_CONFIG_SLOT);
        boolean indexed = handler.countRecords(JID_TEMPLATE_REF, indexFilter) > 0;
        if (indexed) {
            List<Map<String, Object>> rows = pushTemplateToGateway.getObject().listActiveJidTemplateRefRows(handler,
                    tid, Set.of(TemplateSlotSchemas.SERVICE_CONFIG_SLOT));
            return collectNonemptyClusterIds(rows);
        }
        List<Map<String, Object>> rows = handler.listRecords(GRANT, Map.of("ref_template_id", tid), LIST_ALL_CAP, 0);
        return collectNonemptyClusterIds(rows);
    }

    /**
     * Same as {@link #collectClusterIdsForServiceTemplate(DbHandler, String)} with the injected handler.
     *
     * @param templateId template id
     * @return referencing cluster ids
     */
    public Set<String> collectClusterIdsForServiceTemplate(String templateId) {
        return collectClusterIdsForServiceTemplate(handler, templateId);
    }

    /**
     * When an instance adds a service resource reference to a template, {@code jid_template_ref} ref_count +1.
     *
     * <p>Nothing is pushed to the Gateway: {@code _apply_slot_pair_delta} only adjusts the index for ids whose kind
     * cannot be resolved.
     *
     * @param handler database handler
     * @param clusterId instance cluster id
     * @param templateId service configuration template id
     */
    public void recordServiceTemplateRefOnRuntime(DbHandler handler, String clusterId, String templateId) {
        String jid = strip(clusterId);
        String tid = strip(templateId);
        if (jid.isEmpty() || tid.isEmpty()) {
            return;
        }
        pushTemplateToGateway.getObject().applySlotPairDelta(handler, jid, Set.of(serviceConfigSlotPair(tid)),
                Set.of());
    }

    /**
     * Same as {@link #recordServiceTemplateRefOnRuntime(DbHandler, String, String)} with the injected handler.
     *
     * @param clusterId instance cluster id
     * @param templateId service configuration template id
     */
    public void recordServiceTemplateRefOnRuntime(String clusterId, String templateId) {
        recordServiceTemplateRefOnRuntime(handler, clusterId, templateId);
    }

    /**
     * Same as {@link #unrecordServiceTemplateRefOnRuntime(DbHandler, String, String)} with the injected handler.
     *
     * @param clusterId instance cluster id
     * @param templateId service configuration template id
     */
    public void unrecordServiceTemplateRefOnRuntime(String clusterId, String templateId) {
        unrecordServiceTemplateRefOnRuntime(handler, clusterId, templateId);
    }

    /**
     * When an instance removes a service resource reference to a template, {@code jid_template_ref} ref_count -1.
     *
     * @param handler database handler
     * @param clusterId instance cluster id
     * @param templateId service configuration template id
     */
    public void unrecordServiceTemplateRefOnRuntime(DbHandler handler, String clusterId, String templateId) {
        String jid = strip(clusterId);
        String tid = strip(templateId);
        if (jid.isEmpty() || tid.isEmpty()) {
            return;
        }
        pushTemplateToGateway.getObject().applySlotPairDelta(handler, jid, Set.of(),
                Set.of(serviceConfigSlotPair(tid)));
    }

    /**
     * Python {@code _instance_labels}: cluster_id to "name(id)", used to name instances in error messages.
     *
     * @param rows instance rows
     * @return labels by cluster id
     */
    static Map<String, String> instanceLabels(List<Map<String, Object>> rows) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String jid = strip(row.get("cluster_id"));
            String name = strip(row.get("cluster_name"));
            if (!jid.isEmpty()) {
                out.put(jid, !name.isEmpty() && !name.equals(jid) ? name + "(" + jid + ")" : jid);
            }
        }
        return out;
    }

    /**
     * Python {@code _partial_apply_error}: instances that accepted keep the new state while the Manager does not
     * write its DB; returning only the raw Runtime error would hide that.
     *
     * <p>The message is user-facing wire text kept verbatim from Python. Meaning: "{error} (additionally N
     * instance(s) already switched to the new configuration: a, b; nothing was written to the Manager this time;
     * they are re-aligned after a successful retry)".
     *
     * @param exc the Runtime error
     * @param switched labels of the instances that already switched
     * @return the error to raise
     */
    static IllegalArgumentException partialApplyError(Throwable exc, List<String> switched) {
        String message = exc.getMessage() == null ? "" : exc.getMessage();
        return new IllegalArgumentException(message + "\uff08\u53e6\u6709 " + switched.size()
                + " \u4e2a\u5b9e\u4f8b\u5df2\u5207\u6362\u5230\u65b0\u914d\u7f6e\uff1a"
                + String.join("\u3001", switched)
                + "\uff1b\u672c\u6b21\u672a\u5199\u5165 Manager\uff0c\u91cd\u8bd5\u6210\u529f\u540e\u91cd\u65b0"
                + "\u5bf9\u9f50\uff09", exc);
    }

    /**
     * Python {@code _sync_online_instances}: config_sync each online instance of the set in order; when one rejects
     * midway, raise and name the instances that already took effect.
     *
     * <p>No compensating re-push: the Runtime has no rollback interface, and an instance that just accepted the new
     * version is in its drain window, so pushing the old configuration right away would be refused by the same 409
     * gate.
     */
    private void syncOnlineInstances(DbHandler handler, Set<String> clusterIds, String action,
            Map<String, Map<String, Object>> templateOverrides,
            Map<String, Map<String, Object>> containerOverrides) {
        // Python list_instance_rows(handler, runtime_status="online", offset=0, limit=10000); only the rows are used.
        List<Map<String, Object>> onlineRows = handler.listRecords(INSTANCE_TABLE,
                Map.of("runtime_status", "online"), LIST_ALL_CAP, 0);
        Map<String, String> labels = instanceLabels(onlineRows);
        List<String> switched = new ArrayList<>();
        for (String jid : new TreeSet<>(clusterIds)) {
            if (!labels.containsKey(jid)) {
                LOG.info("[push_template_runtime] skip offline instance cluster_id={} action={}", jid, action);
                continue;
            }
            try {
                runtimeConfigSync.getObject().syncRuntimeConfig(handler, jid, null, templateOverrides,
                        containerOverrides);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": log, then name the already-switched instances if any.
                LOG.error("[push_template_runtime] sync failed cluster_id={} action={}", jid, action, exc);
                if (!switched.isEmpty()) {
                    LOG.error("[push_template_runtime] partial apply: action={} already switched={} failed_at={} "
                            + "(manager not written)", action, switched, jid);
                    throw partialApplyError(exc, switched);
                }
                throw exc;
            }
            switched.add(labels.get(jid));
            LOG.info("[push_template_runtime] synced cluster_id={} action={}", jid, action);
        }
    }

    /**
     * After a service configuration template changes, re-push the full Runtime projection to the online instances
     * that reference it.
     *
     * <p>The Runtime has no single-template PATCH, only {@code config_sync}; this must be called <b>before</b> the
     * Manager writes its DB. {@code templateOverride} is the target template row about to be written: the caller
     * writes only after every online instance accepted; if any instance refuses (e.g. 409 CONFIG_SYNC_BUSY) this
     * throws and the Manager DB stays unchanged. {@code containerOverrides} carries the container wire values
     * submitted with the same request and not yet written either.
     *
     * <p>{@code templateOverride} is <b>required and must not be null</b>: config_sync is a full, exclusive contract,
     * and null would make {@code build_runtime_config} treat the template as missing, i.e. make the Runtime delete
     * the instance's templates, containers and scopes.
     *
     * <p>HTTP targets resolve through each instance's {@code runtime_host}; filtering uses
     * {@code runtime_status=online} and does not depend on {@code gateway_status} / {@code gateway_host}.
     *
     * @param handler database handler
     * @param templateId service configuration template id
     * @param templateOverride target template row (required)
     * @param containerOverrides target container wire values, or null
     */
    public void updateServiceTemplateOnReferencingRuntimes(DbHandler handler, String templateId,
            Map<String, Object> templateOverride, Map<String, Map<String, Object>> containerOverrides) {
        if (templateOverride == null) {
            throw new IllegalArgumentException("template_override is required: a None override would drop the "
                    + "template from the full-sync payload and delete it on Runtime");
        }
        String tid = strip(templateId);
        if (tid.isEmpty()) {
            return;
        }
        if (handler.get(SVC_TPL, Map.of("template_id", tid)).isEmpty()) {
            return;
        }
        Set<String> allRefs = collectClusterIdsForServiceTemplate(handler, tid);
        Map<String, Map<String, Object>> templateOverrides = new LinkedHashMap<>();
        templateOverrides.put(tid, templateOverride);
        syncOnlineInstances(handler, allRefs, "update template_id=" + tid, templateOverrides, containerOverrides);
    }

    /**
     * Re-push the full Runtime projection to a set of instances (entry point for shared container template changes).
     *
     * <p>When a container template is bound by several runtime templates or instances, re-pushing per template would
     * sync the same instance repeatedly; this de-duplicates by {@code cluster_id} and runs config_sync once per
     * instance. Must be called <b>before</b> the Manager writes its DB, with the target container wire values in
     * {@code containerOverrides}; if any online instance refuses this throws and the Manager DB stays unchanged
     * (same as {@link #updateServiceTemplateOnReferencingRuntimes}).
     *
     * @param handler database handler
     * @param clusterIds instance cluster ids
     * @param containerOverrides target container wire values, or null
     */
    public void updateServiceTemplateOnReferencingJids(DbHandler handler, Collection<String> clusterIds,
            Map<String, Map<String, Object>> containerOverrides) {
        Set<String> wanted = new TreeSet<>();
        for (String jid : clusterIds) {
            wanted.add(strip(jid));
        }
        wanted.remove("");
        if (wanted.isEmpty()) {
            return;
        }
        syncOnlineInstances(handler, wanted, "update source=container_template", null, containerOverrides);
    }
}
