/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.identity.core.federation;

import com.openjiuwen.manager.identity.infrastructure.Utils;
import com.openjiuwen.manager.identity.models.IdentityModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.service.ExternalIdentity;
import com.openjiuwen.runtime.service.FederatedIdentityStore;
import com.openjiuwen.runtime.service.FederationBindingError;
import com.openjiuwen.runtime.service.FederationConnection;
import com.openjiuwen.runtime.service.LocalPrincipal;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Port of identity_center/core/federation/store.py.
 *
 * <p>Transactional federation identity store backed by the Identity Center DB. Maps an external subject to local
 * user/org rows in one DB transaction.
 */
public class IdentityCenterFederatedIdentityStore extends FederatedIdentityStore {

    private static final int MAX_ATTEMPTS = 3;

    private final SQLAlchemyHandler handler;
    private final Clock clock;
    private final Supplier<String> hexIds;
    private final String users;
    private final String orgs;
    private final String memberships;
    private final String connections;
    private final String identities;
    private final String roleMappings;

    /**
     * Creates the store on the shared Identity Center database.
     *
     * @param handler Identity Center DB handler; must be a {@link SQLAlchemyHandler}
     * @throws IllegalArgumentException when the handler is not transactional or the tables are not registered
     */
    public IdentityCenterFederatedIdentityStore(DbHandler handler) {
        this(handler, Clock.systemUTC());
    }

    /**
     * Creates the store with an explicit clock.
     *
     * @param handler Identity Center DB handler; must be a {@link SQLAlchemyHandler}
     * @param clock clock for timestamps
     * @throws IllegalArgumentException when the handler is not transactional or the tables are not registered
     */
    public IdentityCenterFederatedIdentityStore(DbHandler handler, Clock clock) {
        this(handler, clock, () -> UUID.randomUUID().toString().replace("-", ""));
    }

    /**
     * Creates the store with an explicit clock and user-id source (tests replace Python {@code uuid4().hex}).
     *
     * @param handler Identity Center DB handler; must be a {@link SQLAlchemyHandler}
     * @param clock clock for timestamps
     * @param hexIds source of the hex suffix of new {@code fuser_} user ids
     * @throws IllegalArgumentException when the handler is not transactional or the tables are not registered
     */
    IdentityCenterFederatedIdentityStore(DbHandler handler, Clock clock, Supplier<String> hexIds) {
        if (!(handler instanceof SQLAlchemyHandler sql)) {
            throw new IllegalArgumentException("federated identity store requires a SQLAlchemy DB handler");
        }
        this.handler = sql;
        this.clock = clock;
        this.hexIds = hexIds;
        this.users = registered(IdentityModels.IDENTITY_USER_TABLE_DEF.tableName());
        this.orgs = registered(IdentityModels.IDENTITY_ORG_TABLE_DEF.tableName());
        this.memberships = registered(IdentityModels.IDENTITY_USER_ORG_MEMBERSHIP_TABLE_DEF.tableName());
        this.connections = registered(IdentityModels.FEDERATION_CONNECTION_TABLE_DEF.tableName());
        this.identities = registered(IdentityModels.FEDERATED_IDENTITY_TABLE_DEF.tableName());
        this.roleMappings = registered(IdentityModels.FEDERATION_ROLE_MAPPING_TABLE_DEF.tableName());
    }

    private String registered(String tableName) {
        // Mirrors handler.get_table(...): fails fast when the table was not initialised.
        return handler.getTable(tableName).tableName();
    }

    @Override
    public LocalPrincipal resolveOrCreate(FederationConnection connection, ExternalIdentity identity) {
        validateBinding(connection, identity);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                return resolveOrCreateOnce(connection, identity);
            } catch (DataAccessException exc) {
                // Concurrent first login: one transaction wins the unique external identity key. Retry the
                // complete operation so the current verified claims still refresh the user's profile and
                // effective role.
                if (!isIntegrityError(exc) || attempt == MAX_ATTEMPTS - 1) {
                    throw exc;
                }
                sleepBeforeRetry(attempt, exc);
            }
        }
        throw new AssertionError("unreachable");
    }

    @Override
    public Optional<LocalPrincipal> find(String connectionId, String issuer, String externalSubject) {
        String identityKey = externalIdentityKey(connectionId, issuer, externalSubject);
        return handler.inTransaction(status -> {
            Optional<Map<String, Object>> identityRow = handler.get(identities, Map.of("identity_key", identityKey));
            if (identityRow.isEmpty()) {
                return Optional.<LocalPrincipal>empty();
            }
            validateIdentityRow(identityRow.get(), connectionId, issuer, externalSubject);
            Optional<Map<String, Object>> connectionRow =
                    handler.get(connections, Map.of("connection_id", connectionId));
            Optional<Map<String, Object>> userRow =
                    handler.get(users, Map.of("user_id", identityRow.get().get("user_id")));
            if (connectionRow.isEmpty() || userRow.isEmpty()) {
                throw new FederationBindingError("federated identity references missing connection or user");
            }
            Object attributes = identityRow.get().get("attributes");
            List<String> roles = resolveRoles(connectionId, connectionRow.get(), attributes);
            return Optional.of(principal(connectionRow.get(), userRow.get(), attributes, roles));
        });
    }

    /**
     * The Identity Center owns the shared database lifecycle.
     */
    @Override
    public void close() {
        // Nothing to release: the database handler belongs to the application.
    }

    private LocalPrincipal resolveOrCreateOnce(FederationConnection connection, ExternalIdentity identity) {
        return handler.inTransaction(status -> {
            Optional<Map<String, Object>> connectionRow =
                    handler.get(connections, Map.of("connection_id", connection.connectionId()));
            validateConnectionRow(connection, connectionRow);
            ensureActiveOrg(connection);
            List<String> roles = resolveRoles(connection.connectionId(), connectionRow.get(), identity.attributes());
            // IdP roles are no longer mapped to identity_user.is_admin.

            String identityKey = externalIdentityKey(
                    identity.connectionId(), identity.issuer(), identity.externalSubject());
            Optional<Map<String, Object>> identityRow =
                    handler.get(identities, Map.of("identity_key", identityKey));
            if (identityRow.isPresent()) {
                validateIdentityRow(identityRow.get(), identity.connectionId(), identity.issuer(),
                        identity.externalSubject());
            }
            OffsetDateTime now = Utils.utcNow(clock);
            String userId;
            if (identityRow.isEmpty()) {
                userId = "fuser_" + hexIds.get();
                Map<String, Object> user = new LinkedHashMap<>();
                user.put("user_id", userId);
                user.put("display_name", identity.displayName());
                user.put("is_admin", false);
                user.put("status", "active");
                user.put("created_at", now);
                user.put("updated_at", now);
                handler.create(users, user);
                Map<String, Object> external = new LinkedHashMap<>();
                external.put("connection_id", identity.connectionId());
                external.put("issuer", identity.issuer());
                external.put("external_subject", identity.externalSubject());
                external.put("identity_key", identityKey);
                external.put("user_id", userId);
                external.put("attributes", identity.attributes());
                external.put("first_login_at", now);
                external.put("last_login_at", now);
                external.put("created_at", now);
                external.put("updated_at", now);
                handler.create(identities, external);
                handler.create(memberships, membership(userId, connection.organizationId(), now));
            } else {
                userId = pyStr(identityRow.get().get("user_id"));
                if (handler.get(users, Map.of("user_id", userId)).isEmpty()) {
                    throw new FederationBindingError("federated identity references a missing local user");
                }
                Map<String, Object> profile = new LinkedHashMap<>();
                profile.put("display_name", identity.displayName());
                profile.put("updated_at", now);
                handler.update(users, Map.of("user_id", userId), profile);
                Map<String, Object> login = new LinkedHashMap<>();
                login.put("attributes", identity.attributes());
                login.put("last_login_at", now);
                login.put("updated_at", now);
                handler.update(identities, Map.of("id", identityRow.get().get("id")), login);
                Map<String, Object> membershipFilter = new LinkedHashMap<>();
                membershipFilter.put("user_id", userId);
                membershipFilter.put("group_id", connection.organizationId());
                if (handler.get(memberships, membershipFilter).isEmpty()) {
                    handler.create(memberships, membership(userId, connection.organizationId(), now));
                }
            }
            Map<String, Object> userRow = handler.get(users, Map.of("user_id", userId))
                    .orElseThrow(() -> new FederationBindingError("local user was not persisted"));
            return principal(connectionRow.get(), userRow, identity.attributes(), roles);
        });
    }

    private static Map<String, Object> membership(String userId, String groupId, OffsetDateTime now) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("user_id", userId);
        row.put("group_id", groupId);
        row.put("created_at", now);
        row.put("updated_at", now);
        return row;
    }

    private List<String> resolveRoles(String connectionId, Map<String, Object> connectionRow, Object attributes) {
        Set<String> roles = new TreeSet<>();
        roles.add(pyStr(connectionRow.get("default_role")));
        Map<?, ?> claims = attributes instanceof Map<?, ?> map ? map : Map.of();
        List<Map<String, Object>> mappings =
                handler.listRecords(roleMappings, Map.of("connection_id", connectionId), Integer.MAX_VALUE, 0);
        for (Map<String, Object> mapping : mappings) {
            Set<String> claimValues = claimValues(claims.get(pyStr(mapping.get("claim_name"))));
            if (claimValues.contains(pyStr(mapping.get("claim_value")))) {
                roles.add(pyStr(mapping.get("local_role")));
            }
        }
        List<String> sorted = new ArrayList<>();
        for (String role : roles) {
            if (!role.isEmpty()) {
                sorted.add(role);
            }
        }
        return sorted;
    }

    private void ensureActiveOrg(FederationConnection connection) {
        Optional<Map<String, Object>> org = handler.get(orgs, Map.of("group_id", connection.organizationId()));
        if (org.isEmpty()) {
            OffsetDateTime now = Utils.utcNow(clock);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("group_id", connection.organizationId());
            row.put("display_name", connection.organizationName());
            row.put("status", "active");
            row.put("created_at", now);
            row.put("updated_at", now);
            handler.create(orgs, row);
            return;
        }
        if (!"active".equals(pyStr(org.get().get("status")))) {
            throw new FederationBindingError("federation organization is not active");
        }
    }

    /**
     * Build a compact, case-sensitive key for one verified external identity: SHA-256 over each value's UTF-8 bytes
     * prefixed with their 8-byte big-endian length, as lower-case hex.
     *
     * @param connectionId connection id
     * @param issuer issuer
     * @param externalSubject external subject
     * @return 64-character hex digest
     */
    static String externalIdentityKey(String connectionId, String issuer, String externalSubject) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exc) {
            throw new IllegalStateException("SHA-256 is unavailable", exc);
        }
        for (String value : new String[] {connectionId, issuer, externalSubject}) {
            byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Long.BYTES).putLong(encoded.length).array());
            digest.update(encoded);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void validateIdentityRow(Map<String, Object> identityRow, String connectionId, String issuer,
            String externalSubject) {
        List<String> persisted = List.of(
                pyStr(identityRow.get("connection_id")),
                pyStr(identityRow.get("issuer")),
                pyStr(identityRow.get("external_subject")));
        if (!persisted.equals(List.of(connectionId, issuer, externalSubject))) {
            throw new FederationBindingError("federated identity key collision");
        }
    }

    private static void validateConnectionRow(FederationConnection connection, Optional<Map<String, Object>> row) {
        if (row.isEmpty()) {
            throw new FederationBindingError("federation connection is not persisted");
        }
        List<String> expected = List.of(connection.issuer(), connection.organizationId(), connection.defaultRole());
        List<String> actual = List.of(
                pyStr(row.get().get("issuer")),
                pyStr(row.get().get("group_id")),
                pyStr(row.get().get("default_role")));
        if (!actual.equals(expected)) {
            throw new FederationBindingError(
                    "persisted federation connection does not match trusted configuration");
        }
        if (!"active".equals(pyStr(row.get().get("status")))) {
            throw new FederationBindingError("federation connection is not active");
        }
    }

    private static LocalPrincipal principal(Map<String, Object> connectionRow, Map<String, Object> userRow,
            Object attributes, List<String> roles) {
        Map<?, ?> claims = attributes instanceof Map<?, ?> map ? map : Map.of();
        Object email = claims.get("email");
        String emailText = truthy(email) ? pyStr(email) : "";
        return new LocalPrincipal(
                pyStr(userRow.get("user_id")),
                pyStr(connectionRow.get("group_id")),
                pyStr(userRow.get("display_name")),
                emailText.isEmpty() ? null : emailText,
                roles,
                "federated:" + pyStr(connectionRow.get("connection_id")));
    }

    private static Set<String> claimValues(Object value) {
        Set<String> values = new TreeSet<>();
        if (value instanceof String text) {
            String normalized = pyStrip(text);
            if (!normalized.isEmpty()) {
                values.add(normalized);
            }
            return values;
        }
        if (value instanceof Collection<?> items) {
            for (Object item : items) {
                String normalized = pyStrip(pyStr(item));
                if (!normalized.isEmpty()) {
                    values.add(normalized);
                }
            }
        }
        return values;
    }

    /** Python {@code str.strip()} without arguments (Unicode whitespace as {@code str.isspace()} defines it). */
    static String pyStrip(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && isPySpace(value.charAt(start))) {
            start++;
        }
        while (end > start && isPySpace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(start, end);
    }

    private static boolean isPySpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || (c >= 0x1c && c <= 0x1f) || c == 0x85;
    }

    /** Python truthiness for JSON values. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof Collection<?> items) {
            return !items.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    /** Python {@code str(value)} for DB and JSON scalars. */
    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        return Objects.toString(value);
    }

    private static boolean isIntegrityError(DataAccessException exc) {
        if (exc instanceof DataIntegrityViolationException) {
            return true;
        }
        for (Throwable cause = exc; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLIntegrityConstraintViolationException) {
                return true;
            }
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if (state != null && state.startsWith("23")) {
                    return true;
                }
                // SQLite reports SQLITE_CONSTRAINT (19), possibly as an extended result code.
                if ("org.sqlite.SQLiteException".equals(sql.getClass().getName())
                        && (sql.getErrorCode() & 0xff) == 19) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void sleepBeforeRetry(int attempt, DataAccessException cause) {
        try {
            Thread.sleep(10L * (attempt + 1));
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            IllegalStateException interrupted = new IllegalStateException("federated login retry interrupted", exc);
            interrupted.addSuppressed(cause);
            throw interrupted;
        }
    }
}
