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
 * Port of manager_server/models/agent_definition_models.py.
 *
 * Agent template ({@code agent_definition}) table definition.
 *
 * <p>Maintained manually by administrators: {@code (agent_config_template_id, runtime_template_id)} is unique, and
 * {@code agent_id} is still derived stably from that combination; the template name columns are no longer written,
 * the list queries template names by template id in real time. {@code deleted} / {@code deleted_reason} and the
 * snapshot columns are kept for compatibility with historical data and are no longer used by current logic.
 *
 * @since 2026-12-18
 */
public final class AgentDefinitionModels {
    /**
     * Table {@code agent_definition}.
     */
    public static final TableDefinition AGENT_DEFINITION_TABLE_DEF = new TableDefinition(
            "agent_definition",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                ColumnDefinition.of("agent_id", "string").length(43).nullable(false),
                ColumnDefinition.of("agent_name", "string").length(128).nullable(false),
                ColumnDefinition.of("agent_config_template_id", "string").length(100).nullable(false),
                ColumnDefinition.of("runtime_template_id", "string").length(100).nullable(false),
                // Snapshot columns: only for list display and troubleshooting; refreshed with the latest
                // template names on sync.
                ColumnDefinition.of("agent_config_template_name", "string").length(128).nullable(true),
                ColumnDefinition.of("runtime_template_name", "string").length(128).nullable(true),
                ColumnDefinition.of("deleted", "boolean").nullable(false).defaultValue(false),
                ColumnDefinition.of("deleted_reason", "string").length(32).nullable(true),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                new IndexDefinition(List.of("agent_id"), true),
                // PG identifiers are limited to 63 chars; the auto-generated ix_<table>_<cols...> name
                // would be too long
                new IndexDefinition(
                        List.of("agent_config_template_id", "runtime_template_id"), true, "uq_agent_id_rt_id"),
                new IndexDefinition(List.of("runtime_template_id"), false),
                new IndexDefinition(List.of("agent_name"), false)));

    private AgentDefinitionModels() {
    }
}
