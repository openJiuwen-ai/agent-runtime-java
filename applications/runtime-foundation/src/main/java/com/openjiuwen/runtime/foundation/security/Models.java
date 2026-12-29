/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of the module-level constants of foundation/security/models.py.
 *
 * <p>Security data models, enums and persisted table definitions. Keys travel in memory as 32-byte
 * raw encodings and are stored as base64 text.
 *
 * @since 2026-12-18
 */
public final class Models {
    /** Envelope algorithm id (X25519 agreement + HKDF-SHA256 derivation + AES-256-GCM encryption). */
    public static final String DEK_ALGORITHM = "X25519-HKDF-SHA256+AES-256-GCM";

    /**
     * Local key pairs (new standalone table on the foundation DB handler): one pair per purpose
     * per node; the purpose is the primary key.
     */
    public static final TableDefinition SECURITY_LOCAL_KEY_TABLE_DEF = new TableDefinition(
            "security_local_key",
            List.of(
                    ColumnDefinition.of("purpose", "string").length(32).primaryKey(true).nullable(false),
                    ColumnDefinition.of("algorithm", "string").length(32).nullable(false),
                    ColumnDefinition.of("private_key", "string").length(512).nullable(false),
                    ColumnDefinition.of("public_key", "string").length(256).nullable(false),
                    ColumnDefinition.of("fingerprint", "string").length(128).nullable(false),
                    ColumnDefinition.of("key_version", "string").length(32).nullable(false).defaultValue("v1"),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of());

    /**
     * Peer public keys: unique by (peer_id, purpose) with the synthetic primary key
     * {@code record_id = "<peer_id>::<purpose>"}.
     */
    public static final TableDefinition SECURITY_PEER_KEY_TABLE_DEF = new TableDefinition(
            "security_peer_key",
            List.of(
                    ColumnDefinition.of("record_id", "string").length(160).primaryKey(true).nullable(false),
                    ColumnDefinition.of("peer_id", "string").length(128).nullable(false),
                    ColumnDefinition.of("purpose", "string").length(32).nullable(false),
                    ColumnDefinition.of("algorithm", "string").length(32).nullable(false),
                    ColumnDefinition.of("public_key", "string").length(256).nullable(false),
                    ColumnDefinition.of("fingerprint", "string").length(128).nullable(false),
                    ColumnDefinition.of("key_version", "string").length(32).nullable(false).defaultValue("v1"),
                    ColumnDefinition.of("status", "string").length(32).nullable(false).defaultValue("bound"),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("peer_id"), false),
                    new IndexDefinition(List.of("purpose"), false)));

    private Models() {
    }
}
