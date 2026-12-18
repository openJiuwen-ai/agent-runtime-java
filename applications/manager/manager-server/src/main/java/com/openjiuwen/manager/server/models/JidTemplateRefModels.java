/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.models;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of manager_server/models/jid_template_ref_models.py.
 *
 * Gateway / Runtime template reference index table {@code jid_template_ref} (MDB).
 *
 * <p>Gateway regular templates use {@code template_ref} slots (such as default_model); the Runtime service config
 * uses {@code slot=service_config} and coexists in the same table.
 *
 * @since 2026-12-18
 */
public final class JidTemplateRefModels {
    /**
     * Table {@code jid_template_ref} (composite primary key cluster_id, slot, template_id; no reserve columns).
     */
    public static final TableDefinition JID_TEMPLATE_REF_TABLE_DEF = new TableDefinition(
            "jid_template_ref",
            List.of(
                ColumnDefinition.of("cluster_id", "string").length(64).primaryKey(true).nullable(false),
                ColumnDefinition.of("slot", "string").length(128).primaryKey(true).nullable(false),
                ColumnDefinition.of("template_id", "string").length(100).primaryKey(true).nullable(false),
                ColumnDefinition.of("ref_count", "integer").nullable(false).defaultValue(0),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                new IndexDefinition(List.of("template_id"), false)));

    private JidTemplateRefModels() {
    }
}
