/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDef;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of manager_server/models/application_config_models.py.
 *
 * <p>Application configuration table definitions.
 *
 * @since 2026-12-18
 */
public final class ApplicationConfigModels {
    /**
     * Table {@code log_masking_rule}: per-cluster log masking rules.
     */
    public static final TableDefinition LOG_MASKING_RULE_TABLE_DEF = new TableDefinition(
            "log_masking_rule",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("rule_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("rule_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("description", "string").length(512).nullable(true),
                    ColumnDefinition.of("pattern", "string").length(512).nullable(false),
                    ColumnDefinition.of("replacement", "string").length(64).nullable(false).defaultValue("******"),
                    ColumnDefinition.of("priority", "integer").nullable(false),
                    ColumnDefinition.of("with_fingerprint", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("source", "string").length(16).nullable(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id", "rule_id"), true)));

    /**
     * Table {@code cron_policy}: per-cluster cron job policy.
     */
    public static final TableDefinition CRON_POLICY_TABLE_DEF = new TableDefinition(
            "cron_policy",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    // Number of cron jobs allowed to run at the same time from the UI.
                    // 0 means no new job may be enabled from the UI.
                    ColumnDefinition.of("max_jobs_per_user", "integer").nullable(false).defaultValue(5),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code user_preference_default}: per-cluster default user preferences.
     */
    public static final TableDefinition USER_PREFERENCE_DEFAULT_TABLE_DEF = new TableDefinition(
            "user_preference_default",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("preferred_language", "string").length(8).nullable(false),
                    // Aligned with the Gateway default row; may stay hidden in the UI for this release.
                    ColumnDefinition.of("extras", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code model_response_language_default}: per-cluster default model response language.
     */
    public static final TableDefinition MODEL_RESPONSE_LANGUAGE_DEFAULT_TABLE_DEF = new TableDefinition(
            "model_response_language_default",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("model_response_language", "string").length(8)
                            .nullable(false).defaultValue("auto"),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code logging_config}: per-cluster log levels.
     */
    public static final TableDefinition LOGGING_CONFIG_TABLE_DEF = new TableDefinition(
            "logging_config",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("level", "string").length(16).nullable(false).defaultValue("INFO"),
                    ColumnDefinition.of("console_level", "string").length(16).nullable(true),
                    ColumnDefinition.of("gateway", "string").length(16).nullable(true),
                    ColumnDefinition.of("channel", "string").length(16).nullable(true),
                    ColumnDefinition.of("agent_server", "string").length(16).nullable(true),
                    ColumnDefinition.of("full", "string").length(16).nullable(true),
                    // Root level of openjiuwen core. Nullable, no default; the worker uses INFO when empty.
                    ColumnDefinition.of("harness", "string").length(16).nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Web outbound content masking config: a single document per cluster, overwritten as a whole by PUT,
     * aligned with the Gateway {@code content_masking_config}.
     */
    public static final TableDefinition CONTENT_MASKING_CONFIG_TABLE_DEF = new TableDefinition(
            "content_masking_config",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(false),
                    // [{"title": str, "pattern": str}], at most 32 entries
                    ColumnDefinition.of("rules", "json").nullable(false),
                    ColumnDefinition.of("source", "string").length(16).nullable(false).defaultValue("manager"),
                    ColumnDefinition.of("revision", "integer").nullable(false).defaultValue(1),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code task_memory_config} (Python private name {@code _TASK_MEMORY_CONFIG_TABLE_DEF}).
     */
    public static final TableDefinition TASK_MEMORY_CONFIG_TABLE_DEF = new TableDefinition(
            "task_memory_config",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("enabled", "boolean").nullable(false).defaultValue(false),
                    ColumnDefinition.of("llm_model", "string").length(256).nullable(true),
                    ColumnDefinition.of("embedding_model", "string").length(256).nullable(true),
                    ColumnDefinition.of("api_key", "string").length(512).nullable(true),
                    ColumnDefinition.of("api_base", "string").length(1024).nullable(true),
                    ColumnDefinition.of("retrieval_algo", "string").length(64).nullable(true),
                    ColumnDefinition.of("summary_algo", "string").length(64).nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code memory_config} (Python private name {@code _MEMORY_CONFIG_TABLE_DEF}).
     */
    public static final TableDefinition MEMORY_CONFIG_TABLE_DEF = new TableDefinition(
            "memory_config",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("body", "json").nullable(true),
                    ColumnDefinition.of("source", "string").length(16).nullable(false).defaultValue("manager"),
                    ColumnDefinition.of("revision", "integer").nullable(false).defaultValue(1),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    /**
     * Table {@code audit_log_config}: per-cluster audit log config.
     */
    public static final TableDefinition AUDIT_LOG_CONFIG_TABLE_DEF = new TableDefinition(
            "audit_log_config",
            TableDef.withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("cluster_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("schema_version", "string").length(32).nullable(false).defaultValue("1.0.0"),
                    ColumnDefinition.of("otel_enabled", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("otel_endpoint", "string").length(512).nullable(true),
                    ColumnDefinition.of("otel_protocol", "string").length(16).nullable(false).defaultValue("grpc"),
                    ColumnDefinition.of("data_center", "string").length(32).nullable(false).defaultValue("N"),
                    ColumnDefinition.of("system_code", "string").length(64).nullable(false).defaultValue("-"),
                    ColumnDefinition.of("node", "string").length(128).nullable(true),
                    ColumnDefinition.of("ntp_servers", "json").nullable(false),
                    ColumnDefinition.of("ntp_sync_interval", "string").length(32).nullable(false).defaultValue("300s"),
                    ColumnDefinition.of("ntp_max_offset_ms", "integer").nullable(false).defaultValue(500),
                    ColumnDefinition.of("ntp_failover", "boolean").nullable(false).defaultValue(true),
                    ColumnDefinition.of("body", "json").nullable(false),
                    ColumnDefinition.of("source", "string").length(16).nullable(false).defaultValue("manager"),
                    ColumnDefinition.of("revision", "integer").nullable(false).defaultValue(1),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("cluster_id"), true)));

    private ApplicationConfigModels() {
    }
}
