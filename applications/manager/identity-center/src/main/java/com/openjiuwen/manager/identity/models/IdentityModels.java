/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.models;

import static com.openjiuwen.runtime.foundation.db.TableDef.withReserveColumns;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.TableDefinition;

import java.util.List;

/**
 * Port of identity_center/models/identity_models.py.
 *
 * <p>Identity service table definitions: user / authentication identity / refresh session / organization /
 * membership.
 *
 * <p>This is the authoritative data source for "person + credentials + directory (organization/membership)",
 * independent of the claw_manager management database. Authentication is decoupled from identity:
 * {@code identity_user} stores the identity/role, {@code auth_identity} stores directly verifiable identities such
 * as local passwords. Enterprise federated identities use separate trusted-connection and external-identity mapping
 * tables, so issuer and connection_id are never encoded into the provider string. Platform configuration such as
 * bots / visibility / templates stays in the management database.
 *
 * @since 2026-12-18
 */
public final class IdentityModels {
    /**
     * Reserved group_id for "no organization" (avoids special-casing NULL; visibility and queries stay uniform).
     */
    public static final String NO_ORG_GROUP_ID = "__none__";

    /** Table {@code identity_user}. */
    public static final TableDefinition IDENTITY_USER_TABLE_DEF = new TableDefinition(
            "identity_user",
            withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    // Business key; only [A-Za-z0-9_-] is allowed, validated in the application layer by
                    // validate_identity_id.
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false).unique(true),
                    ColumnDefinition.of("display_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("is_admin", "boolean").nullable(false).defaultValue(Boolean.FALSE),
                    ColumnDefinition.of("status", "string").length(16).nullable(false).defaultValue("active"),
                    // The former "data" column was unused: replaced by reserve1~5.
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))));

    /** Table {@code identity_org}. */
    public static final TableDefinition IDENTITY_ORG_TABLE_DEF = new TableDefinition(
            "identity_org",
            withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    // Business key; only [A-Za-z0-9_-] is allowed, validated in the application layer by
                    // validate_identity_id.
                    ColumnDefinition.of("group_id", "string").length(64).nullable(false).unique(true),
                    ColumnDefinition.of("display_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("status", "string").length(16).nullable(false).defaultValue("active"),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))));

    /**
     * User to organization, many-to-many. The default "no organization" means no real membership row exists at all
     * (classified automatically).
     */
    public static final TableDefinition IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF = new TableDefinition(
            "identity_user_org_membership",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("group_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("user_id", "group_id"), true)));

    /**
     * Credential-type authentication identity: currently stores the local username/password; enterprise federated
     * identities use the separate mapping table below. One user may own several credentials verified directly by
     * the identity center; changing a credential does not change the business principal.
     */
    public static final TableDefinition AUTH_IDENTITY_TABLE_DEF = new TableDefinition(
            "auth_identity",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("provider", "string").length(32).nullable(false),
                    ColumnDefinition.of("external_subject", "string").length(256).nullable(false),
                    ColumnDefinition.of("credential", "string").length(512).nullable(true),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("provider", "external_subject"), true),
                    new IndexDefinition(List.of("user_id"), false)));

    /**
     * Refresh session: the refresh token is persisted and can be revoked/rotated (the access JWT is self-contained
     * and not persisted).
     */
    public static final TableDefinition AUTH_SESSION_TABLE_DEF = new TableDefinition(
            "auth_session",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("refresh_token", "string").length(128).nullable(false).unique(true),
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("expires_at", "datetime").nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("user_id"), false)));

    /**
     * JWT signing keys. Follows the persistence pattern of claw_manager {@code manager_identity}, but this table,
     * database and algorithm are independent (RSA PEM text).
     */
    public static final TableDefinition AUTH_JWT_SIGNING_KEY_TABLE_DEF = new TableDefinition(
            "auth_jwt_signing_key",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("key_id", "string").length(32).nullable(false).unique(true),
                    // "RS256"
                    ColumnDefinition.of("sign_alg", "string").length(32).nullable(false),
                    // PKCS8 PEM
                    ColumnDefinition.of("private_key", "string").length(4096).nullable(false),
                    // SPKI PEM
                    ColumnDefinition.of("public_key", "string").length(1024).nullable(false),
                    // "v1"
                    ColumnDefinition.of("key_version", "string").length(32).nullable(false),
                    // SHA-256 hex of the public PEM
                    ColumnDefinition.of("fingerprint", "string").length(128).nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)));

    /** Federated authentication connection: a stable binding of a trusted issuer to one local organization. */
    public static final TableDefinition FEDERATION_CONNECTION_TABLE_DEF = new TableDefinition(
            "federation_connection",
            withReserveColumns(List.of(
                    ColumnDefinition.of("connection_id", "string").length(64).primaryKey(true).nullable(false),
                    ColumnDefinition.of("provider_type", "string").length(32).nullable(false),
                    ColumnDefinition.of("issuer", "string").length(512).nullable(false),
                    ColumnDefinition.of("group_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("name", "string").length(128).nullable(false),
                    ColumnDefinition.of("default_role", "string").length(32).nullable(false).defaultValue("member"),
                    ColumnDefinition.of("status", "string").length(16).nullable(false).defaultValue("active"),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("issuer"), false),
                    new IndexDefinition(List.of("group_id"), false)));

    /**
     * Stable external identity key. identity_key is a length-delimited SHA-256 digest of connection_id, issuer and
     * external_subject, so database index length limits and case-insensitive collations cannot change identity
     * matching semantics. One external subject maps to exactly one local user; one user may bind several external
     * identities.
     */
    public static final TableDefinition FEDERATED_IDENTITY_TABLE_DEF = new TableDefinition(
            "federated_identity",
            withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("connection_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("issuer", "string").length(512).nullable(false),
                    ColumnDefinition.of("external_subject", "string").length(256).nullable(false),
                    ColumnDefinition.of("identity_key", "string").length(64).nullable(false),
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("attributes", "json").nullable(false),
                    ColumnDefinition.of("first_login_at", "datetime").nullable(false),
                    ColumnDefinition.of("last_login_at", "datetime").nullable(false),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(List.of("identity_key"), true, "uq_federated_identity_subject"),
                    new IndexDefinition(List.of("user_id"), false)));

    /**
     * Auditable trusted authorization mapping: exact claim value verified by the provider -> local role. Arbitrary
     * role/is_admin values carried by the callback are never trusted directly.
     */
    public static final TableDefinition FEDERATION_ROLE_MAPPING_TABLE_DEF = new TableDefinition(
            "federation_role_mapping",
            withReserveColumns(List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("connection_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("claim_name", "string").length(128).nullable(false),
                    ColumnDefinition.of("claim_value", "string").length(256).nullable(false),
                    ColumnDefinition.of("local_role", "string").length(32).nullable(false),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false))),
            List.of(
                    new IndexDefinition(
                            List.of("connection_id", "claim_name", "claim_value", "local_role"),
                            true,
                            "uq_federation_role_mapping_rule"),
                    new IndexDefinition(List.of("connection_id"), false)));

    /**
     * Browser federated login state and one-time exchange codes. Only the SHA-256 of the code is stored, never the
     * plaintext.
     */
    public static final TableDefinition FEDERATION_LOGIN_STATE_TABLE_DEF = new TableDefinition(
            "federation_login_state",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("request_id", "string").length(128).nullable(false).unique(true),
                    ColumnDefinition.of("connection_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("return_to", "string").length(512).nullable(false),
                    ColumnDefinition.of("expires_at", "datetime").nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)));

    /** One-time federated login codes (stored as SHA-256 hashes). */
    public static final TableDefinition FEDERATION_LOGIN_CODE_TABLE_DEF = new TableDefinition(
            "federation_login_code",
            List.of(
                    ColumnDefinition.of("id", "integer").primaryKey(true).autoincrement(true).nullable(false),
                    ColumnDefinition.of("code_hash", "string").length(64).nullable(false).unique(true),
                    ColumnDefinition.of("user_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("expires_at", "datetime").nullable(false),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("user_id"), false)));

    /** All identity tables, in creation order. */
    public static final List<TableDefinition> IDENTITY_TABLE_DEFINITIONS = List.of(
            IDENTITY_USER_TABLE_DEF,
            AUTH_IDENTITY_TABLE_DEF,
            AUTH_SESSION_TABLE_DEF,
            IDENTITY_ORG_TABLE_DEF,
            IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF,
            AUTH_JWT_SIGNING_KEY_TABLE_DEF,
            FEDERATION_CONNECTION_TABLE_DEF,
            FEDERATED_IDENTITY_TABLE_DEF,
            FEDERATION_ROLE_MAPPING_TABLE_DEF,
            FEDERATION_LOGIN_STATE_TABLE_DEF,
            FEDERATION_LOGIN_CODE_TABLE_DEF);

    private IdentityModels() {
    }
}
