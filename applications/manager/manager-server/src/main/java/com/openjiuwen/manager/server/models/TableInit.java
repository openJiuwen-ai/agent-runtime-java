/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.manager.server.core.authz.Service;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Port of manager_server/models/table_init.py.
 *
 * <p>Claw Manager table initialisation (idempotent).
 *
 * <p>Table structure evolution is frozen: existing columns, indexes and constraints must not change and no
 * version upgrade migrations are provided; later changes may only enable {@code reserve*} columns or add whole
 * tables. The cross-dialect special case is {@link #ensureModelTemplateNameCiUnique(DbHandler)} (not a version
 * migration).
 *
 * <p>Documentation sync (mandatory): when enabling a reserve column, adding a table or changing this class, the
 * enterprise database table structure design document of the <b>agent-runtime</b> repository (under
 * {@code docs/jiuwenswarm-ee/zh/}) must be updated in the same change (version record plus the "usage" column of
 * the affected table; unused {@code reserve*} columns are marked "unused").
 *
 * @since 2026-12-18
 */
@Component
public class TableInit {
    /**
     * Every manager table, in creation order (Python {@code ALL_TABLE_DEFINITIONS}).
     */
    public static final List<TableDefinition> ALL_TABLE_DEFINITIONS;

    private static final Logger LOG = LoggerFactory.getLogger(TableInit.class);

    /** Case-insensitive unique {@code template_name} on PG/SQLite (dialect difference, not an upgrade migration). */
    private static final String MODEL_TEMPLATE_NAME_LOWER_INDEX = "uq_model_template_name_lower";

    static {
        List<TableDefinition> all = new ArrayList<>();
        all.add(InstanceModels.INSTANCE_INFO_TABLE_DEF);
        all.add(LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF);
        all.add(KeyModels.MANAGER_IDENTITY_TABLE_DEF);
        all.add(KeyModels.INSTANCE_ENC_PUBKEY_TABLE_DEF);
        all.add(ApplicationConfigModels.TASK_MEMORY_CONFIG_TABLE_DEF);
        all.add(ApplicationConfigModels.LOG_MASKING_RULE_TABLE_DEF);
        all.add(ApplicationConfigModels.LOGGING_CONFIG_TABLE_DEF);
        all.add(ApplicationConfigModels.CONTENT_MASKING_CONFIG_TABLE_DEF);
        all.add(ApplicationConfigModels.CRON_POLICY_TABLE_DEF);
        all.add(ApplicationConfigModels.USER_PREFERENCE_DEFAULT_TABLE_DEF);
        all.add(ApplicationConfigModels.MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF);
        all.add(ApplicationConfigModels.MEMORY_CONFIG_TABLE_DEF);
        all.add(ApplicationConfigModels.AUDIT_LOG_CONFIG_TABLE_DEF);
        all.add(TemplateModels.A2A_OUTBOUND_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.A2A_OUTBOUND_DISCOVERY_TABLE_DEF);
        all.add(TemplateModels.A2A_DISCOVERY_SETTINGS_TABLE_DEF);
        all.add(TemplateModels.A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.MODEL_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.EMBEDDING_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.EXTENSION_CONFIG_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.SKILL_PREBUILT_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.EXPERT_PACKAGE_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.PERMISSIONS_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.EXECUTION_GUARD_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.ADVANCED_CONFIG_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.A2UI_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.RECOMMENDATION_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.REACT_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.MCP_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.SOURCE_CONFIG_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.SERVICE_CONFIG_CONTAINER_TABLE_DEF);
        all.add(TemplateModels.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        all.add(TemplateModels.AGENT_TEMPLATE_TABLE_DEF);
        all.add(AgentDefinitionModels.AGENT_DEFINITION_TABLE_DEF);
        all.add(JidTemplateRefModels.JID_TEMPLATE_REF_TABLE_DEF);
        all.addAll(InstanceAccessModels.INSTANCE_ACCESS_TABLE_DEFINITIONS);
        all.addAll(InstanceResourceModels.INSTANCE_RESOURCE_TABLE_DEFINITIONS);
        all.addAll(AuthzModels.AUTHZ_TABLE_DEFINITIONS);
        all.addAll(QuotaModels.QUOTA_TABLE_DEFINITIONS);
        all.addAll(ApprovalModels.APPROVAL_TABLE_DEFINITIONS);
        all.add(DeploymentModels.DEPLOYMENT_TASK_TABLE_DEF);
        all.add(DeploymentModels.DEPLOYMENT_LOG_TABLE_DEF);
        all.add(DeploymentModels.DEPLOYMENT_DEFAULT_ENV_TABLE_DEF);
        ALL_TABLE_DEFINITIONS = Collections.unmodifiableList(all);
    }

    private final Service authzService;

    /**
     * Creates the table initialiser.
     *
     * @param authzService authz service module ({@code core/authz/service.py}) used to seed the defaults
     */
    public TableInit(Service authzService) {
        this.authzService = Objects.requireNonNull(authzService, "authzService");
    }

    /**
     * Creates every manager table (idempotent), adds the PG/SQLite case-insensitive model template name index
     * and seeds the authz defaults (Python {@code init_all_tables}).
     *
     * @param handler database handler
     */
    public void initAllTables(DbHandler handler) {
        for (TableDefinition tableDef : ALL_TABLE_DEFINITIONS) {
            handler.initTable(tableDef);
        }
        // Dialect alignment: add the LOWER(template_name) unique index on PG/SQLite (not an upgrade migration).
        ensureModelTemplateNameCiUnique(handler);
        authzService.seedAuthzDefaults(handler);
    }

    /**
     * Adds the {@code LOWER(template_name)} functional unique index on PG/SQLite (cross-dialect alignment).
     *
     * <p>On MariaDB/MySQL {@code uq_model_template_name_ci} is already declared in the TableDefinition and created
     * by {@code initTable} (case-insensitive under the *_ci column collation), so it is skipped here. The
     * foundation IndexDefinition cannot express a functional index, so new databases also need this path.
     *
     * @param handler database handler
     */
    static void ensureModelTemplateNameCiUnique(DbHandler handler) {
        if (!(handler instanceof SQLAlchemyHandler)) {
            return;
        }
        SQLAlchemyHandler sqlHandler = (SQLAlchemyHandler) handler;
        String dialect = sqlHandler.getDialectName();
        if ("mysql".equals(dialect)) {
            return;
        }
        String tableName = TemplateModels.MODEL_TEMPLATE_TABLE_DEF.tableName();
        try {
            sqlHandler.inTransaction(status -> {
                migrate(sqlHandler, tableName);
                return Boolean.TRUE;
            });
        } catch (DataAccessException exc) {
            String message = String.valueOf(rootMessage(exc)).toLowerCase(Locale.ROOT);
            boolean already = message.contains("duplicate key name")
                    || message.contains("already exists")
                    || message.contains("1061");
            if (already) {
                return;
            }
            LOG.warn("create {} failed (case-insensitive duplicates may exist): {}",
                    MODEL_TEMPLATE_NAME_LOWER_INDEX, exc.toString());
        }
    }

    private static void migrate(SQLAlchemyHandler handler, String tableName) {
        if (!handler.hasTable(tableName)) {
            return;
        }
        Set<String> indexNames = new HashSet<>();
        for (Map<String, Object> idx : handler.inspectIndexes(tableName)) {
            Object name = idx.get("name");
            if (name instanceof String && !((String) name).isEmpty()) {
                indexNames.add((String) name);
            }
        }
        if (indexNames.contains(MODEL_TEMPLATE_NAME_LOWER_INDEX)) {
            return;
        }
        String table = handler.quoteIdentifier(tableName);
        String col = handler.quoteIdentifier("template_name");
        String idx = handler.quoteIdentifier(MODEL_TEMPLATE_NAME_LOWER_INDEX);
        handler.getJdbcTemplate().execute("CREATE UNIQUE INDEX " + idx + " ON " + table + " (LOWER(" + col + "))");
        LOG.info("created {} on {}", MODEL_TEMPLATE_NAME_LOWER_INDEX, tableName);
    }

    /** Python {@code str(exc.orig)}: message of the driver-level cause. */
    private static String rootMessage(Throwable exc) {
        Throwable cur = exc;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.toString() : cur.getMessage();
    }
}
