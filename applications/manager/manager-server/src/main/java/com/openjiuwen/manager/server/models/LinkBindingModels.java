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
 * Port of manager_server/models/link_binding_models.py.
 *
 * Instance link binding table.
 *
 * <p>{@code *_active_key} only has a value while the binding is active and carries a unique index: the database
 * guarantees that the same Gateway or Runtime cannot be bound to two JiuwenClaw instances at once; after unbinding
 * it is set to NULL and can safely be bound again.
 *
 * @since 2026-12-18
 */
public final class LinkBindingModels {
    /**
     * Table {@code instance_link_binding}.
     */
    public static final TableDefinition INSTANCE_LINK_BINDING_TABLE_DEF = new TableDefinition(
            "instance_link_binding",
            TableDef.withReserveColumns(List.of(
                ColumnDefinition.of("cluster_id", "string").length(64).primaryKey(true).nullable(false),
                ColumnDefinition.of("mtls_binding_id", "string").length(64).nullable(false),
                ColumnDefinition.of("mtls_binding_epoch", "integer").nullable(false),
                ColumnDefinition.of("protocol_version", "string").length(32).nullable(false),
                ColumnDefinition.of("mtls_gateway_endpoint", "string").length(128).nullable(false),
                ColumnDefinition.of("mtls_runtime_endpoint", "string").length(128).nullable(false),
                ColumnDefinition.of("mtls_gateway_active_key", "string").length(128).nullable(true),
                ColumnDefinition.of("mtls_runtime_active_key", "string").length(128).nullable(true),
                ColumnDefinition.of("gateway_cert_fingerprint", "string").length(128).nullable(false),
                ColumnDefinition.of("runtime_cert_fingerprint", "string").length(128).nullable(false),
                ColumnDefinition.of("agentserver_cert_fingerprint", "string").length(128).nullable(false),
                ColumnDefinition.of("trust_bundle_ref", "string").length(512).nullable(false),
                ColumnDefinition.of("status", "string").length(32).nullable(false).defaultValue("bound"),
                ColumnDefinition.of("bound_at", "datetime").nullable(false),
                ColumnDefinition.of("unbound_at", "datetime").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_by", "string").length(64).nullable(false),
                ColumnDefinition.of("data", "json").nullable(true))),
            List.of(
                new IndexDefinition(List.of("mtls_binding_id"), true, "uq_link_binding_mtls_binding_id"),
                new IndexDefinition(List.of("mtls_gateway_active_key"), true, "uq_link_binding_gateway_active"),
                new IndexDefinition(List.of("mtls_runtime_active_key"), true, "uq_link_binding_runtime_active"),
                new IndexDefinition(List.of("status"), false, "ix_link_binding_status")));

    private LinkBindingModels() {
    }
}
