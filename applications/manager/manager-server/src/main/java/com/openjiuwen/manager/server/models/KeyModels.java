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
 * Port of manager_server/models/key_models.py.
 *
 * Config distribution key tables (<b>new standalone tables; existing tables such as instance_info are never
 * altered</b>).
 *
 * <ul>
 *   <li>{@code manager_identity}: the Manager's own Ed25519 signing key pair (singleton, private key protected
 *       locally).</li>
 *   <li>{@code instance_enc_pubkey}: the X25519 encryption public key each instance Gateway hands over during the
 *       handshake.</li>
 * </ul>
 *
 * @since 2026-12-18
 */
public final class KeyModels {
    /**
     * Manager signing key pair (singleton, fixed primary key id="default").
     */
    public static final TableDefinition MANAGER_IDENTITY_TABLE_DEF = new TableDefinition(
            "manager_identity",
            List.of(
                ColumnDefinition.of("id", "string").length(32).primaryKey(true).nullable(false),
                ColumnDefinition.of("sign_alg", "string").length(32).nullable(false),
                ColumnDefinition.of("private_key", "string").length(512).nullable(false),
                ColumnDefinition.of("public_key", "string").length(256).nullable(false),
                ColumnDefinition.of("key_version", "string").length(32).nullable(false),
                ColumnDefinition.of("fingerprint", "string").length(128).nullable(false),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of());

    /**
     * Encryption public key of each instance Gateway (handed over during the handshake), linked to the instance
     * by cluster_id.
     */
    public static final TableDefinition INSTANCE_ENC_PUBKEY_TABLE_DEF = new TableDefinition(
            "instance_enc_pubkey",
            List.of(
                ColumnDefinition.of("cluster_id", "string").length(64).primaryKey(true).nullable(false),
                ColumnDefinition.of("enc_alg", "string").length(32).nullable(false),
                ColumnDefinition.of("public_key", "string").length(256).nullable(false),
                ColumnDefinition.of("fingerprint", "string").length(128).nullable(false),
                ColumnDefinition.of("status", "string").length(32).nullable(false).defaultValue("bound"),
                ColumnDefinition.of("bound_at", "datetime").nullable(false),
                ColumnDefinition.of("data", "json").nullable(true),
                ColumnDefinition.of("created_at", "datetime").nullable(false),
                ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                new IndexDefinition(List.of("status"), false)));

    private KeyModels() {
    }
}
