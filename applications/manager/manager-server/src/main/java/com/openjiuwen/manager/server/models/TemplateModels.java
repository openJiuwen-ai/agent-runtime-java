/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Port of manager_server/models/template_models.py.
 *
 * <p>Template table definitions: model_template, embedding_template, extension_config_template,
 * skill_prebuilt_template, expert_package_template, permissions_template, execution_guard_template, the A2A
 * templates, service_config_container, service_config_template and agent_template (auto-increment {@code id}
 * primary key; external references use the UUID business key).
 *
 * @since 2026-12-18
 */
public final class TemplateModels {
    /**
     * Reserve column claimed by {@code service_config_container}: {@code reserve1} holds {@code restart_policy}
     * (k8s container-level restart policy Always/OnFailure/Never or null; only effective in the init layout).
     *
     * <p>Table structure evolution is frozen: existing tables get no new named columns, extensions use the
     * reserve columns; enabling a meaning must be mirrored in the enterprise database table structure document
     * under {@code docs/jiuwenswarm-ee/zh/} of the agent-runtime repository.
     */
    public static final String SERVICE_CONFIG_CONTAINER_RESTART_POLICY_COLUMN = "reserve1";

    /**
     * Reserve column claimed by {@code service_config_template}: {@code reserve5} holds
     * {@code init_sidecar_container_ids} (ordered subset of sidecars for the init layout, a JSON array; list
     * order = initContainers start order).
     */
    public static final String SERVICE_CONFIG_TEMPLATE_INIT_SIDECAR_COLUMN = "reserve5";

    /**
     * Table {@code model_template}.
     */
    public static final TableDefinition MODEL_TEMPLATE_TABLE_DEF = new TableDefinition(
            "model_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("model_type", "json").nullable(false),
                    ColumnDefinition.of("model_tags", "json").nullable(true),
                    ColumnDefinition.of("api_base", "string").length(512).nullable(false),
                    ColumnDefinition.of("api_key", "string").length(4096).nullable(false),
                    ColumnDefinition.of("model_id", "string").length(128).nullable(false),
                    ColumnDefinition.of("model_provider", "string").length(64).nullable(false),
                    ColumnDefinition.of("parameters", "json").nullable(true),
                    ColumnDefinition.of("timeout", "integer").nullable(false).defaultValue(360),
                    ColumnDefinition.of("retry_count", "integer").nullable(false).defaultValue(3),
                    ColumnDefinition.of("verify_ssl", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true),
                    // MariaDB/MySQL columns mostly use a *_ci collation, so this unique index is case-insensitive.
                    // PG/SQLite are case-sensitive by default: TableInit.ensureModelTemplateNameCiUnique
                    // adds a LOWER(template_name) functional unique index (cross-dialect alignment, not a
                    // version upgrade migration).
                    new IndexDefinition(List.of("template_name"), true, "uq_model_template_name_ci")));

    /**
     * Table {@code embedding_template}.
     */
    public static final TableDefinition EMBEDDING_TEMPLATE_TABLE_DEF = new TableDefinition(
            "embedding_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("embed_tags", "json").nullable(true),
                    ColumnDefinition.of("api_base", "string").length(512).nullable(false),
                    ColumnDefinition.of("api_key", "string").length(4096).nullable(false),
                    ColumnDefinition.of("model_id", "string").length(128).nullable(false),
                    ColumnDefinition.of("model_provider", "string").length(64).nullable(false),
                    ColumnDefinition.of("parameters", "json").nullable(true),
                    ColumnDefinition.of("client_config", "json").nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code extension_config_template}.
     */
    public static final TableDefinition EXTENSION_CONFIG_TEMPLATE_TABLE_DEF = new TableDefinition(
            "extension_config_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("component", "string").length(32).nullable(false),
                    ColumnDefinition.of("hook_type", "string").length(32).nullable(false),
                    ColumnDefinition.of("hook_config", "json").nullable(false),
                    ColumnDefinition.of("custom_config", "json").nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code skill_prebuilt_template}.
     */
    public static final TableDefinition SKILL_PREBUILT_TEMPLATE_TABLE_DEF = new TableDefinition(
            "skill_prebuilt_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("skill_id", "string").length(512).nullable(false),
                    ColumnDefinition.of("package_url", "string").length(2048).nullable(true),
                    ColumnDefinition.of("source_id", "string").length(64).nullable(true),
                    ColumnDefinition.of("version_id", "string").length(128).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code expert_package_template}.
     */
    public static final TableDefinition EXPERT_PACKAGE_TEMPLATE_TABLE_DEF = new TableDefinition(
            "expert_package_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("packages", "json").nullable(false),
                    // Swarmflow enterprise policy (enterprise minimal access design, section 4.2): a JSON object
                    // with keys allowed / default_enabled / max_workflows / agents_per_run / max_agents_total /
                    // swarmflow_budget; the key whitelist and value constraints are in
                    // schemas/template_schemas.py::SwarmflowConfig.
                    ColumnDefinition.of("swarmflow", "json").nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("revision", "integer").nullable(false).defaultValue(0),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code a2a_outbound_template}.
     */
    public static final TableDefinition A2A_OUTBOUND_TEMPLATE_TABLE_DEF = new TableDefinition(
            "a2a_outbound_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("a2a_tags", "json").nullable(true),
                    ColumnDefinition.of("source_url", "string").length(2048).nullable(false),
                    ColumnDefinition.of("card_path", "string").length(512).nullable(false),
                    ColumnDefinition.of("registration_key", "string").length(71).nullable(true),
                    ColumnDefinition.of("agent_card", "json").nullable(false),
                    ColumnDefinition.of("card_fingerprint", "string").length(128).nullable(false),
                    ColumnDefinition.of("card_revision", "integer").nullable(false).defaultValue(1),
                    ColumnDefinition.of("selected_interface", "json").nullable(false),
                    ColumnDefinition.of("credential", "string").length(4096).nullable(true),
                    ColumnDefinition.of("connect_timeout_seconds", "float").nullable(false).defaultValue(10.0),
                    ColumnDefinition.of("sync_wait_seconds", "float").nullable(false).defaultValue(120.0),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("pending_revision", "json").nullable(true),
                    ColumnDefinition.of("last_checked_at", "datetime").nullable(true),
                    ColumnDefinition.of("last_error_code", "string").length(64).nullable(true),
                    ColumnDefinition.of("last_error_summary", "string").length(512).nullable(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true),
                    new IndexDefinition(List.of("registration_key"), true)));

    /**
     * Table {@code a2a_outbound_discovery}.
     */
    public static final TableDefinition A2A_OUTBOUND_DISCOVERY_TABLE_DEF = new TableDefinition(
            "a2a_outbound_discovery",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("discovery_id", "string").length(128).nullable(false),
                    ColumnDefinition.of("payload", "json").nullable(false),
                    ColumnDefinition.of("expires_at", "datetime").nullable(false),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(true))),
            List.of(
                    new IndexDefinition(List.of("discovery_id"), true)));

    /**
     * Table {@code a2a_discovery_settings}.
     */
    public static final TableDefinition A2A_DISCOVERY_SETTINGS_TABLE_DEF = new TableDefinition(
            "a2a_discovery_settings",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("settings_id", "string").length(32).nullable(false),
                    ColumnDefinition.of("allow_http", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("allow_private_network", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("allow_public_http", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("settings_id"), true)));

    /**
     * Table {@code a2a_access_policy_template}.
     *
     * {@code member_template_ids} defaults to a new empty list per insert (Python {@code default=list}).
     */
    public static final TableDefinition A2A_ACCESS_POLICY_TEMPLATE_TABLE_DEF = new TableDefinition(
            "a2a_access_policy_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("policy_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("policy_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("mode", "string").length(16).nullable(false),
                    ColumnDefinition.of("member_template_ids", "json")
                            .nullable(false).defaultValue((Supplier<Object>) ArrayList::new),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("revision", "integer").nullable(false).defaultValue(1),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("policy_id"), true)));

    /**
     * Table {@code permissions_template}.
     */
    public static final TableDefinition PERMISSIONS_TEMPLATE_TABLE_DEF = new TableDefinition(
            "permissions_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("body", "json").nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code execution_guard_template}.
     */
    public static final TableDefinition EXECUTION_GUARD_TEMPLATE_TABLE_DEF = new TableDefinition(
            "execution_guard_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("body", "json").nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * React run policy template: the whole react config is stored in the {@code data} JSON
     * column (no longer split into columns).
     */
    public static final TableDefinition REACT_TEMPLATE_TABLE_DEF = new TableDefinition(
            "react_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Advanced config template: four boolean columns plus a reserved {@code data}
     * column; referenced through {@code agent_template.template_ref.advanced_config}.
     */
    public static final TableDefinition ADVANCED_CONFIG_TEMPLATE_TABLE_DEF = new TableDefinition(
            "advanced_config_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("progressive_tool_enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("progressive_tool_optimize", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("a4p_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("enable_kv_cache_affinity", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * A2UI template: referenced through {@code agent_template.template_ref.a2ui}.
     * {@code enabled} says whether the recipe is enabled; {@code a2ui_enabled} maps to the runtime
     * {@code config.a2ui.enabled}.
     */
    public static final TableDefinition A2UI_TEMPLATE_TABLE_DEF = new TableDefinition(
            "a2ui_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("a2ui_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("protocol_version", "string").length(16).nullable(false).defaultValue("0.8"),
                    ColumnDefinition.of("stream_validation_enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("dev_smoke_tools_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Recommendation template: referenced through
     * {@code agent_template.template_ref.recommendation}.
     */
    public static final TableDefinition RECOMMENDATION_TEMPLATE_TABLE_DEF = new TableDefinition(
            "recommendation_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("topic_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("prompt_enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("model", "string").length(128).nullable(false).defaultValue(""),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code mcp_template}.
     */
    public static final TableDefinition MCP_TEMPLATE_TABLE_DEF = new TableDefinition(
            "mcp_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("mcp_entry", "json").nullable(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Table {@code source_config_template}.
     */
    public static final TableDefinition SOURCE_CONFIG_TEMPLATE_TABLE_DEF = new TableDefinition(
            "source_config_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("kind", "string").length(32).nullable(false),
                    ColumnDefinition.of("source_entry", "json").nullable(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true),
                    new IndexDefinition(List.of("kind"))));

    /**
     * Container spec catalog (aligned with the Runtime {@code service_config_container}; platform-global, no
     * {@code cluster_id}). Templates reference it through {@code main_container_id} /
     * {@code sidecar_container_ids}; create/update UPSERT this table. {@code command}/{@code args} are aligned
     * with the Runtime (existing databases must add the columns with a manual ALTER). The section JSON columns
     * hold the internal canonical form (snake_case keys).
     */
    public static final TableDefinition SERVICE_CONFIG_CONTAINER_TABLE_DEF = new TableDefinition(
            "service_config_container",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("container_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("name", "string").length(128).nullable(false),
                    ColumnDefinition.of("image", "string").length(512).nullable(false),
                    ColumnDefinition.of("image_pull_policy", "string").length(64)
                            .nullable(false).defaultValue("IfNotPresent"),
                    ColumnDefinition.of("ports", "json").nullable(true),
                    ColumnDefinition.of("env", "json").nullable(true),
                    ColumnDefinition.of("env_from", "json").nullable(true),
                    ColumnDefinition.of("resources", "json").nullable(true),
                    ColumnDefinition.of("volume_mounts", "json").nullable(true),
                    ColumnDefinition.of("security_context", "json").nullable(true),
                    ColumnDefinition.of("command", "json").nullable(true),
                    ColumnDefinition.of("args", "json").nullable(true),
                    ColumnDefinition.of("readiness_probe", "json").nullable(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("container_id"), true)));

    /**
     * Table {@code service_config_template}.
     */
    public static final TableDefinition SERVICE_CONFIG_TEMPLATE_TABLE_DEF = new TableDefinition(
            "service_config_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false).defaultValue(""),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("namespace", "string").length(128).nullable(false).defaultValue("default"),
                    ColumnDefinition.of("node_name", "string").length(128).nullable(true),
                    // Pod-level securityContext.fsGroup (aligned with the Runtime; existing databases need a
                    // manual ALTER)
                    ColumnDefinition.of("fs_group", "integer").nullable(true),
                    ColumnDefinition.of("pod_name", "string").length(128).nullable(false).defaultValue("agentserver"),
                    ColumnDefinition.of("sse_path", "string").length(128).nullable(false).defaultValue("/sse"),
                    ColumnDefinition.of("kubeconfig", "string").length(512).nullable(true),
                    ColumnDefinition.of("ready_timeout", "integer").nullable(false).defaultValue(300),
                    ColumnDefinition.of("ready_poll_interval", "integer").nullable(false).defaultValue(2),
                    // Container specs are referenced from the catalog through main_container_id /
                    // sidecar_container_ids; volumes holds the pod-level volume definitions (aligned with
                    // the Runtime three-part layout).
                    ColumnDefinition.of("main_container_id", "string").length(100).nullable(true),
                    ColumnDefinition.of("sidecar_container_ids", "json").nullable(true),
                    ColumnDefinition.of("volumes", "json").nullable(true),
                    // Custom pod labels (class A)
                    ColumnDefinition.of("pod_labels", "json").nullable(true),
                    // The four policy columns use the same names as the Runtime/wire terms (formerly the EE names
                    // min_idle_services/service_concurrency/service_ttl/session_concurrency; existing databases
                    // need a manual RENAME).
                    ColumnDefinition.of("min_idle_pods", "integer").nullable(false).defaultValue(0),
                    ColumnDefinition.of("pod_concurrency", "integer").nullable(false).defaultValue(2),
                    ColumnDefinition.of("pod_ttl", "integer").nullable(false).defaultValue(300),
                    ColumnDefinition.of("scope_concurrency", "integer").nullable(false).defaultValue(3),
                    ColumnDefinition.of("session_ttl", "integer").nullable(false).defaultValue(60),
                    ColumnDefinition.of("message_timeout", "integer").nullable(false).defaultValue(600),
                    // Periodic AgentServer rebuild (class B)
                    ColumnDefinition.of("periodic_refresh_enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("periodic_refresh_times", "json").nullable(true),
                    ColumnDefinition.of("periodic_refresh_timezone", "string").length(64)
                            .nullable(false).defaultValue("Asia/Shanghai"),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    /**
     * Formerly the table {@code bot}. Platform-global agent template catalog (no
     * {@code cluster_id}); the external business key is {@code template_id}.
     */
    public static final TableDefinition AGENT_TEMPLATE_TABLE_DEF = new TableDefinition(
            "agent_template",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("template_id", "string").length(100).nullable(false),
                    ColumnDefinition.of("template_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("agent_tags", "json").nullable(true),
                    ColumnDefinition.of("template_ref", "json").nullable(true),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("template_id"), true)));

    private TemplateModels() {
    }
}
