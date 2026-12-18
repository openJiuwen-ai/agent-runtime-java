/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import com.openjiuwen.manager.server.core.applicationconfig.AuditLogConfig;
import com.openjiuwen.manager.server.core.applicationconfig.ContentMaskingConfig;
import com.openjiuwen.manager.server.core.applicationconfig.CronPolicy;
import com.openjiuwen.manager.server.core.applicationconfig.LogMaskingRule;
import com.openjiuwen.manager.server.core.applicationconfig.LoggingConfig;
import com.openjiuwen.manager.server.core.applicationconfig.MemoryConfig;
import com.openjiuwen.manager.server.core.applicationconfig.ModelResponseLanguageDefault;
import com.openjiuwen.manager.server.core.applicationconfig.TaskMemoryConfig;
import com.openjiuwen.manager.server.core.applicationconfig.UserPreferenceDefault;
import com.openjiuwen.manager.server.core.instanceresource.RuntimeConfigSync;
import com.openjiuwen.manager.server.core.quota.ClusterSync;
import com.openjiuwen.manager.server.core.template.PushAgentTemplateToGateway;
import com.openjiuwen.manager.server.core.template.PushTemplateToGateway;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.models.ApplicationConfigModels;
import com.openjiuwen.manager.server.models.InstanceAccessModels;
import com.openjiuwen.manager.server.models.InstanceResourceModels;
import com.openjiuwen.manager.server.models.JidTemplateRefModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/**
 * Port of manager_server/core/instance/instance_data_lifecycle.py.
 *
 * <p>Instance lifecycle: bootstrap on registration, and clean-up of Manager MDB / Gateway GDB / Runtime data on
 * deletion.
 *
 * @since 2026-12-18
 */
@Component
public class InstanceDataLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(InstanceDataLifecycle.class);

    private static final int LIST_ALL_CAP = 10_000;

    /** Instance-scoped data owned by cluster_id (excluding instance_info itself). */
    private static final List<String> MANAGER_INSTANCE_TABLES = List.of(
            ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF.tableName(),
            ApplicationConfigModels.LOGGING_CONFIG_TABLE_DEF.tableName(),
            ApplicationConfigModels.CONTENT_MASKING_CONFIG_TABLE_DEF.tableName(),
            ApplicationConfigModels.CRON_POLICY_TABLE_DEF.tableName(),
            ApplicationConfigModels.USER_PREFERENCE_DEFAULT_TABLE_DEF.tableName(),
            ApplicationConfigModels.MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF.tableName(),
            ApplicationConfigModels.TASK_MEMORY_CONFIG_TABLE_DEF.tableName(),
            ApplicationConfigModels.MEMORY_CONFIG_TABLE_DEF.tableName(),
            ApplicationConfigModels.AUDIT_LOG_CONFIG_TABLE_DEF.tableName(),
            InstanceResourceModels.INSTANCE_AGENT_RESOURCE_TABLE_DEF.tableName(),
            InstanceResourceModels.INSTANCE_SERVICE_RESOURCE_TABLE_DEF.tableName(),
            InstanceAccessModels.INSTANCE_GRANT_TABLE_DEF.tableName());

    private static final String JID_TEMPLATE_REF_TABLE = JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF.tableName();

    private final Collaborators deps;

    /**
     * Collaborating beans. Beans that may depend back on this class (instance service, runtime config sync) are
     * resolved lazily, mirroring the deferred imports of the Python module.
     *
     * @param instanceService instance service module functions
     * @param runtimeConfigSync runtime config sync
     * @param client Manager to Gateway config push client
     * @param clusterIdentity cluster identity push
     * @param templates template push to the Gateway
     * @param agentTemplates agent resource push to the Gateway
     * @param quotaSync quota policy push to the Gateway
     * @param appConfig application config modules
     */
    @Component
    public record Collaborators(ObjectProvider<InstanceServiceModule> instanceService,
            ObjectProvider<RuntimeConfigSync> runtimeConfigSync, Client client, ClusterIdentity clusterIdentity,
            PushTemplateToGateway templates, PushAgentTemplateToGateway agentTemplates, ClusterSync quotaSync,
            AppConfigModules appConfig) {
    }

    /**
     * Application config modules pushed during the bootstrap.
     *
     * @param logging logging config
     * @param taskMemory task memory config
     * @param memory memory config
     * @param auditLog audit log config
     * @param cronPolicy cron policy
     * @param userPreferenceDefault user preference default
     * @param modelResponseLanguageDefault model response language default
     * @param logMaskingRule log masking rules
     * @param contentMasking content masking config
     */
    @Component
    public record AppConfigModules(LoggingConfig logging, TaskMemoryConfig taskMemory, MemoryConfig memory,
            AuditLogConfig auditLog, CronPolicy cronPolicy, UserPreferenceDefault userPreferenceDefault,
            ModelResponseLanguageDefault modelResponseLanguageDefault, LogMaskingRule logMaskingRule,
            ContentMaskingConfig contentMasking) {
    }

    /**
     * Creates the bean.
     *
     * @param deps collaborating beans
     */
    public InstanceDataLifecycle(Collaborators deps) {
        this.deps = deps;
    }

    /** One application config section of the bootstrap: name, optional pre-step and push. */
    private record Section(String name, BiFunction<DbHandler, String, Object> push,
            BiConsumer<DbHandler, String> before) {
    }

    private void seedLogMaskingIfNeeded(DbHandler handler, String clusterId) {
        InstanceServiceModule instanceService = deps.instanceService().getObject();
        if (instanceService.isLogMaskingSeeded(handler, clusterId)) {
            return;
        }
        int seeded = deps.appConfig().logMaskingRule().seedBuiltinLogMaskingRules(handler, clusterId);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put(InstanceServiceModule.LOG_MASKING_SEEDED_KEY, Boolean.TRUE);
        instanceService.mergeInstanceData(handler, clusterId, patch);
        if (seeded != 0) {
            LOG.info("[GatewayBootstrap] seeded {} builtin log_masking_rule row(s) for {}", seeded, clusterId);
        }
    }

    private List<Section> sections() {
        AppConfigModules app = deps.appConfig();
        List<Section> out = new ArrayList<>();
        out.add(new Section("logging", (h, j) -> app.logging().pushLoggingConfigSyncToGateway(h, j), null));
        out.add(new Section("task_memory",
                (h, j) -> app.taskMemory().pushTaskMemoryConfigSyncToGateway(h, j), null));
        out.add(new Section("memory", (h, j) -> app.memory().pushMemoryConfigSyncToGateway(h, j), null));
        out.add(new Section("audit_log", (h, j) -> app.auditLog().pushAuditLogConfigSyncToGateway(h, j), null));
        out.add(new Section("cron_policy", (h, j) -> app.cronPolicy().pushCronPolicySyncToGateway(h, j), null));
        out.add(new Section("user_preference_default",
                (h, j) -> app.userPreferenceDefault().pushUserPreferenceDefaultSyncToGateway(h, j), null));
        out.add(new Section("model_response_language_default",
                (h, j) -> app.modelResponseLanguageDefault().pushModelResponseLanguageDefaultSyncToGateway(h, j),
                null));
        out.add(new Section("log_masking_rule",
                (h, j) -> app.logMaskingRule().pushLogMaskingRulesSyncToGateway(h, j), this::seedLogMaskingIfNeeded));
        out.add(new Section("content_masking",
                (h, j) -> app.contentMasking().pushContentMaskingConfigSyncToGateway(h, j), null));
        out.add(new Section("quota_policies", (h, j) -> deps.quotaSync().syncQuotaPoliciesToGateway(h, j), null));
        return out;
    }

    /**
     * Fully syncs the Manager's authoritative configuration to the Gateway.
     *
     * <p>Typical trigger: {@code gateway_status} goes from pending/offline to online (see
     * {@code maybe_full_sync_gateway_on_online}). Order:
     * <ol>
     *   <li>templates (incl. permissions_template; agent resources depend on them)</li>
     *   <li>agent resources (template_ref.permissions binds the security guard rails)</li>
     *   <li>application config (logging / task-memory / memory / audit-log / cron limits / log masking ...)</li>
     *   <li>cluster identity; failures are only logged and do not interrupt the config above; older Gateways
     *       without that endpoint are skipped the same way</li>
     *   <li>rebuild the Manager-side jid_template_ref index</li>
     * </ol>
     * The instance-level {@code permissions_config} is retired; enterprise permissions go through
     * {@code permissions_template}, pushed with the templates and agent resources in steps 1/2.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return results per section (empty when the id is blank)
     */
    public Map<String, Object> syncDataToGatewayOnRegister(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        Map<String, Object> results = new LinkedHashMap<>();
        if (jid.isEmpty()) {
            return results;
        }
        try {
            results.put("templates", deps.templates().syncReferencedTemplatesToGateway(handler, jid));
        } catch (RuntimeException exc) {
            LOG.warn("[GatewayBootstrap] template sync failed cluster_id={}", jid, exc);
            throw exc;
        }

        try {
            Map<String, Object> agentResult = deps.agentTemplates().pushAgentResourcesSyncToGateway(handler, jid);
            results.put("agent_resources", agentResult);
            if (agentResult != null && Boolean.FALSE.equals(agentResult.get("success_flag"))) {
                // A soft failure does not stop the bootstrap (the rest of the config must still be pushed), but the
                // failure details must surface at error level so that "the Gateway lacks agent resources yet the
                // initialisation looks successful" never happens silently.
                Object inner = agentResult.get("result");
                Object failed = inner instanceof Map ? ((Map<?, ?>) inner).get("failed") : null;
                LOG.error("[GatewayBootstrap] agent resource sync incomplete cluster_id={} failed={}", jid, failed);
            }
        } catch (RuntimeException exc) {
            LOG.warn("[GatewayBootstrap] agent resource sync failed cluster_id={}", jid, exc);
            throw exc;
        }

        for (Section section : sections()) {
            try {
                if (section.before() != null) {
                    section.before().accept(handler, jid);
                }
                results.put(section.name(), section.push().apply(handler, jid));
            } catch (RuntimeException exc) {
                LOG.warn("[GatewayBootstrap] {} sync failed cluster_id={}", section.name(), jid, exc);
                throw exc;
            }
        }

        try {
            results.put("cluster_identity", deps.clusterIdentity().pushClusterIdentityToGateway(handler, jid));
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": the identity push is best effort.
            LOG.warn("[GatewayBootstrap] cluster_identity sync failed cluster_id={}", jid, exc);
            results.put("cluster_identity", new LinkedHashMap<>(Map.of("synced", Boolean.FALSE)));
        }

        try {
            deps.templates().rebuildJidTemplateRefForGateway(handler, jid);
            results.put("jid_template_ref_rebuilt", Boolean.TRUE);
        } catch (RuntimeException exc) {
            LOG.warn("[GatewayBootstrap] jid_template_ref rebuild failed cluster_id={}", jid, exc);
            throw exc;
        }

        LOG.info("[GatewayBootstrap] completed cluster_id={} sections={}", jid, new ArrayList<>(results.keySet()));
        return results;
    }

    private static Map<String, Object> deletePkForRow(String table, Map<String, Object> row, String clusterId) {
        Map<String, Object> pk = new LinkedHashMap<>();
        if (JID_TEMPLATE_REF_TABLE.equals(table)) {
            pk.put("cluster_id", clusterId);
            pk.put("slot", row.get("slot"));
            pk.put("template_id", row.get("template_id"));
            return pk;
        }
        pk.put("id", row.get("id"));
        return pk;
    }

    private static int purgeTableRows(DbHandler handler, String table, String clusterId) {
        List<Map<String, Object>> rows = handler.listRecords(table, Map.of("cluster_id", clusterId), LIST_ALL_CAP, 0);
        int deleted = 0;
        for (Map<String, Object> row : rows) {
            if (handler.delete(table, deletePkForRow(table, row, clusterId))) {
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * Deletes all configuration data of an instance from the Manager MDB (excluding {@code instance_info}).
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return deleted row counts per table (tables without deletions are omitted)
     */
    public Map<String, Integer> purgeManagerInstanceData(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        Map<String, Integer> deletedCounts = new LinkedHashMap<>();
        if (jid.isEmpty()) {
            return deletedCounts;
        }
        for (String table : MANAGER_INSTANCE_TABLES) {
            int count = purgeTableRows(handler, table, jid);
            if (count != 0) {
                deletedCounts.put(table, count);
            }
        }
        int count = purgeTableRows(handler, JID_TEMPLATE_REF_TABLE, jid);
        if (count != 0) {
            deletedCounts.put(JID_TEMPLATE_REF_TABLE, count);
        }
        LOG.info("[InstanceDataLifecycle] purged manager instance data cluster_id={} counts={}", jid, deletedCounts);
        return deletedCounts;
    }

    /** HTTP purge when the instance has a gateway endpoint; false otherwise (never raises). */
    private boolean purgeGatewayViaHttp(String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        if (jid.isEmpty()) {
            return false;
        }
        try {
            deps.client().gatewayRequest(jid, "POST", "/api/v1/instance-data-lifecycle", Map.of("op", "purge"));
            return true;
        } catch (IllegalArgumentException exc) {
            LOG.warn("[InstanceDataLifecycle] gateway purge failed cluster_id={}", jid, exc);
            return false;
        }
    }

    /**
     * Asks the Gateway over HTTP to clean its GDB; skipped when there is no endpoint.
     *
     * @param clusterId instance id
     * @return {@code {"purged": bool}}
     */
    public Map<String, Object> purgeGatewayInstanceData(String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        Map<String, Object> result = new LinkedHashMap<>();
        if (jid.isEmpty()) {
            result.put("purged", Boolean.FALSE);
            return result;
        }
        if (purgeGatewayViaHttp(jid)) {
            result.put("purged", Boolean.TRUE);
            return result;
        }
        LOG.info("[InstanceDataLifecycle] gateway purge skipped cluster_id={} (no endpoint)", jid);
        result.put("purged", Boolean.FALSE);
        return result;
    }

    /**
     * Pushes an empty {@code config_sync} to the instance Runtime, clearing the templates/scopes pushed before.
     *
     * <p>The Runtime only supports full snapshot replacement and has no per-instance purge API; the empty projection
     * {@code {containers: [], templates: [], scopes: []}} deletes what was pushed for this instance. Skipped (never
     * raises) when there is no {@code runtime_host} (and no global fallback) or the push fails.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return {@code {"purged": bool}} plus {@code "skipped": true} when there is no runtime endpoint
     */
    public Map<String, Object> purgeRuntimeInstanceData(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        Map<String, Object> out = new LinkedHashMap<>();
        if (jid.isEmpty()) {
            out.put("purged", Boolean.FALSE);
            return out;
        }
        try {
            // Explicit empty projection: independent of whether the Manager-side resources are deleted yet.
            Map<String, Object> result = deps.runtimeConfigSync().getObject()
                    .syncRuntimeConfig(handler, jid, List.of(), null, null);
            if (result != null && ConfigHostProbe.truthy(result.get("skipped"))) {
                LOG.info("[InstanceDataLifecycle] runtime purge skipped cluster_id={} (no runtime endpoint)", jid);
                out.put("purged", Boolean.FALSE);
                out.put("skipped", Boolean.TRUE);
                return out;
            }
            LOG.info("[InstanceDataLifecycle] runtime config cleared cluster_id={}", jid);
            out.put("purged", Boolean.TRUE);
            return out;
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": a failed runtime purge never blocks the instance deletion.
            LOG.warn("[InstanceDataLifecycle] runtime purge failed cluster_id={}", jid, exc);
            out.put("purged", Boolean.FALSE);
            return out;
        }
    }

    /**
     * Deletes the data of an instance: Runtime / Gateway first, then the Manager MDB.
     *
     * <p>Remote before local, so that no stale projection survives remotely after the Manager rows are gone.
     *
     * @param handler database handler
     * @param clusterId instance id
     * @return {@code runtime}, {@code gateway} and {@code manager} results
     */
    public Map<String, Object> purgeInstanceAllData(DbHandler handler, String clusterId) {
        String jid = clusterId == null ? "" : clusterId.strip();
        Map<String, Object> runtimeResult = purgeRuntimeInstanceData(handler, jid);
        Map<String, Object> gatewayResult = purgeGatewayInstanceData(jid);
        Map<String, Integer> managerCounts = purgeManagerInstanceData(handler, jid);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("runtime", runtimeResult);
        result.put("gateway", gatewayResult);
        result.put("manager", managerCounts);
        return result;
    }
}
