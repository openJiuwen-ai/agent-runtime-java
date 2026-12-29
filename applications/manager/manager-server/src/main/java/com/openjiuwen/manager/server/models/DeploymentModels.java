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
 * Port of manager_server/models/deployment_models.py.
 *
 * Management-plane bootstrap deployment: deployment task / task log / default deployment parameter tables.
 *
 * <p>Tasks are executed by manager-server running deploy.sh as a subprocess (the tool tree ships with the image).
 * State machine: pending → running → success | failed | cancelled | interrupted; a running task whose heartbeat
 * times out (manager restart / replica death) is set to interrupted, and deploy.sh is idempotent so it can be re-run.
 *
 * @since 2026-12-18
 */
public final class DeploymentModels {
    /**
     * Deployment task state machine values (validated by the service layer before writing; only stored here).
     */
    public static final List<String> DEPLOYMENT_STATUS_VALUES = List.of(
            "pending",
            "running",
            "success",
            "failed",
            "cancelled",
            "interrupted");

    /**
     * Table {@code deployment_task}.
     */
    public static final TableDefinition DEPLOYMENT_TASK_TABLE_DEF = new TableDefinition(
            "deployment_task",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("deployment_id", "string").length(64).primaryKey(true).nullable(false),
                // Target namespace (only one active task per namespace at a time, validated by the service layer)
                ColumnDefinition.of("namespace", "string").length(64).nullable(false),
                // Name used to auto-register the instance after a successful deployment
                ColumnDefinition.of("cluster_name", "string").length(128).nullable(false),
                // AGENT_RUNTIME_DEPLOY_MODE (v1 only routing | full)
                ColumnDefinition.of("deploy_mode", "string").length(16).nullable(false),
                ColumnDefinition.of("status", "string").length(16).nullable(false),
                // Current phase: pending | validate | render | preflight | apply | finished
                ColumnDefinition.of("phase", "string").length(32).nullable(false).defaultValue("pending"),
                // Component timeline: {components: {name: {state,index,total,message}}, current, total}
                ColumnDefinition.of("progress", "json").nullable(true),
                // Create request snapshot (namespace/deploy_mode/image overrides/replicas/external DB etc.)
                ColumnDefinition.of("params", "json").nullable(true),
                // Snapshot of the default env actually used at execution time
                // (defaults table values at that time)
                ColumnDefinition.of("defaults_snapshot", "json").nullable(true),
                // Tool tree version stamp (deploy/jiuwenswarm-ee/TOOL_VERSION)
                ColumnDefinition.of("tool_version", "string").length(64).nullable(true),
                // Instance ID auto-registered after success (empty when registration failed,
                // see progress.auto_register)
                ColumnDefinition.of("instance_jid", "string").length(64).nullable(true),
                ColumnDefinition.of("exit_code", "int").nullable(true),
                ColumnDefinition.of("error_summary", "string").length(2048).nullable(true),
                // Cancel request flag (polled by the runner, SIGTERM to the process group)
                ColumnDefinition.of("cancel_requested", "bool").nullable(false).defaultValue(false),
                ColumnDefinition.of("created_by", "string").length(64).nullable(false),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("started_at", "datetime3").nullable(true),
                ColumnDefinition.of("finished_at", "datetime3").nullable(true),
                // Runner heartbeat (reconcile uses it to turn orphaned running tasks into interrupted)
                ColumnDefinition.of("heartbeat_at", "datetime3").nullable(true))),
            List.of(
                new IndexDefinition(List.of("status"), false),
                new IndexDefinition(List.of("namespace", "status"), false),
                new IndexDefinition(List.of("created_at"), false)));

    /**
     * Table {@code deployment_log}.
     */
    public static final TableDefinition DEPLOYMENT_LOG_TABLE_DEF = new TableDefinition(
            "deployment_log",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "bigint").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("deployment_id", "string").length(64).nullable(false),
                // Line number (monotonically increasing; cursor for the frontend after_seq incremental fetch)
                ColumnDefinition.of("seq", "int").nullable(false),
                // A single line is truncated to 2048 chars; once the total exceeds the limit, persisting stops and a
                // truncated marker line is written
                ColumnDefinition.of("content", "string").length(2048).nullable(false),
                ColumnDefinition.of("created_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_at", "datetime3").nullable(true))),
            List.of(
                new IndexDefinition(List.of("deployment_id", "seq"), true)));

    /**
     * Default deployment parameters (single-row table, id fixed to {@code default}): image list / external DB /
     * Redis and other common defaults, seeded from the tool tree .env.example on first read.
     */
    public static final TableDefinition DEPLOYMENT_DEFAULT_ENV_TABLE_DEF = new TableDefinition(
            "deployment_default_env",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "string").length(32).primaryKey(true).nullable(false),
                ColumnDefinition.of("env_json", "json").nullable(false),
                ColumnDefinition.of("created_at", "datetime3").nullable(true),
                ColumnDefinition.of("updated_at", "datetime3").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(true))));

    private DeploymentModels() {
    }
}
