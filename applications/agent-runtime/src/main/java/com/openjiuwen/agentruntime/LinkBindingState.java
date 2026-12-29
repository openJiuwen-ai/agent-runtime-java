/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import com.openjiuwen.runtime.foundation.db.ColumnDefinition;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.IndexDefinition;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkMaterialStore;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/link_binding_state.py.
 *
 * <p>Persistence model of the Runtime's local certificate binding state; unrelated to the Identity Center. This
 * module maps only the Runtime's public state, never the deployment-only sensitive columns. The full material is
 * kept by the deployment tooling in the Gateway database; the Runtime database never stores any role's private
 * key.
 */
@Component
public class LinkBindingState {

    /** Table name. */
    public static final String LINK_BINDING_STATE_TABLE = "link_binding_state";

    /** Service role of this process. */
    public static final String LOCAL_SERVICE_ROLE = "runtime";

    /** Protocol version written into the state. */
    public static final String PROTOCOL_VERSION = "0.0.1";

    /** Table definition (public columns only). */
    public static final TableDefinition LINK_BINDING_STATE_TABLE_DEF = new TableDefinition(
            LINK_BINDING_STATE_TABLE,
            List.of(
                    ColumnDefinition.of("service_role", "string").length(32).primaryKey(true).nullable(false),
                    ColumnDefinition.of("mtls_deployment_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("mtls_binding_id", "string").length(64).nullable(false),
                    ColumnDefinition.of("protocol_version", "string").length(32).nullable(false),
                    ColumnDefinition.of("mtls_binding_epoch", "integer").nullable(false),
                    ColumnDefinition.of("local_cert_pem", "text").nullable(false),
                    ColumnDefinition.of("local_cert_fingerprint", "string").length(128).nullable(false),
                    ColumnDefinition.of("private_key_ref", "string").length(512).nullable(false),
                    ColumnDefinition.of("peer_trust_bundle_pem", "text").nullable(false),
                    ColumnDefinition.of("agentserver_secret_ref", "string").length(253).nullable(false),
                    ColumnDefinition.of("status", "string").length(32).nullable(false).defaultValue("active"),
                    ColumnDefinition.of("data", "json").nullable(true),
                    ColumnDefinition.of("created_at", "datetime").nullable(false),
                    ColumnDefinition.of("updated_at", "datetime").nullable(false)),
            List.of(
                    new IndexDefinition(List.of("mtls_deployment_id"), true,
                            "uq_link_binding_state_mtls_deployment_id"),
                    new IndexDefinition(List.of("mtls_binding_id"), true,
                            "uq_link_binding_state_mtls_binding_id"),
                    new IndexDefinition(List.of("status"), false, "ix_link_binding_state_status")));

    private static final List<String> CHECKED_FIELDS = List.of(
            "mtls_binding_id", "mtls_binding_epoch", "status", "local_cert_fingerprint");

    private final Clock clock;
    private final LinkMaterialStore materialStore;

    /**
     * Creates the bean.
     *
     * @param clock clock for {@code created_at}/{@code updated_at} (Python {@code utc_now()})
     */
    public LinkBindingState(Clock clock) {
        this.clock = clock;
        this.materialStore = new LinkMaterialStore(clock);
    }

    /**
     * Idempotently writes the currently effective public identity into the DB; {@code off} writes nothing.
     *
     * @param db service database
     * @param config link configuration
     * @return the stored (or deployment-managed) row; empty for off / incomplete observe material
     * @throws LinkProfileError when the persisted state is newer, revoked, managed elsewhere, or changed
     *     concurrently
     */
    public Optional<Map<String, Object>> syncLocalLinkBindingState(DbHandler db, LinkMTLSConfig config) {
        if (config.mode() == LinkMTLSMode.OFF) {
            return Optional.empty();
        }
        if (config.identity() == null || isBlank(config.certFile()) || isBlank(config.caFile())) {
            // observe allows an incomplete preflight only; never write a half identity record.
            return Optional.empty();
        }

        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("service_role", "runtime");
        payload.put("mtls_deployment_id", config.identity().mtlsDeploymentId());
        payload.put("mtls_binding_id", config.identity().mtlsBindingId());
        payload.put("protocol_version", PROTOCOL_VERSION);
        payload.put("mtls_binding_epoch", config.identity().mtlsBindingEpoch());
        payload.put("local_cert_pem", readText(config.certFile()));
        payload.put("local_cert_fingerprint", config.certFingerprint());
        payload.put("private_key_ref", config.keyFile() == null ? "" : config.keyFile());
        payload.put("peer_trust_bundle_pem", readText(config.caFile()));
        payload.put("agentserver_secret_ref", config.agentserverSecret());
        payload.put("status", "active");
        payload.put("updated_at", now);

        Map<String, String> roleFilter = Map.of("service_role", LOCAL_SERVICE_ROLE);
        Optional<Map<String, Object>> row = db.get(LINK_BINDING_STATE_TABLE, roleFilter);
        boolean required = config.profile() != null
                && "database".equals(config.profile().current().get("persistence"));
        boolean managed;
        try {
            managed = materialStore.assertManagedState(engineOf(db), LOCAL_SERVICE_ROLE, config.identity(),
                    (String) payload.get("local_cert_fingerprint"), required);
        } catch (SQLException exc) {
            throw new UncategorizedSQLException("assert_managed_state", null, exc);
        }
        if (managed) {
            // Deployment owns the authorized state; service startup is read-only.
            return row;
        }
        LinkMaterialStore.assertBindingStateCompatible(row.orElse(null), config.identity(),
                (String) payload.get("local_cert_fingerprint"));
        if (row.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("created_at", now);
            data.put("data", null);
            data.putAll(payload);
            return Optional.of(db.create(LINK_BINDING_STATE_TABLE, data));
        }
        Map<String, Object> current = row.get();
        boolean hasEpoch = current.containsKey("mtls_binding_epoch");
        long previousEpoch = intOrZero(current.get("mtls_binding_epoch"));
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("service_role", LOCAL_SERVICE_ROLE);
        if (hasEpoch) {
            filters.put("mtls_binding_epoch", previousEpoch);
            filters.put("status", current.getOrDefault("status", "active"));
        }
        Optional<Map<String, Object>> updated = db.update(LINK_BINDING_STATE_TABLE, filters, payload);
        // DBHandler.update re-reads with the OLD filters, so an epoch change may
        // return None even after a successful conditional update.
        if (hasEpoch) {
            updated = db.get(LINK_BINDING_STATE_TABLE, roleFilter);
            boolean mismatch = updated.isEmpty();
            if (!mismatch) {
                for (String key : CHECKED_FIELDS) {
                    if (!pyEq(updated.get().get(key), payload.get(key))) {
                        mismatch = true;
                        break;
                    }
                }
            }
            if (mismatch) {
                throw new LinkProfileError(
                        "link binding state changed concurrently; restart with the current profile");
            }
        }
        return updated;
    }

    /**
     * Python {@code isinstance(db, SQLAlchemyHandler)} + {@code db.get_engine()}.
     */
    private static Optional<DataSource> engineOf(DbHandler db) {
        if (!(db instanceof SQLAlchemyHandler handler)) {
            return Optional.empty();
        }
        try {
            return Optional.of(handler.getEngine());
        } catch (IllegalStateException exc) {
            throw new LinkProfileError("database must be connected before loading binding", exc);
        }
    }

    private static String readText(String path) {
        try {
            return Files.readString(Path.of(path), StandardCharsets.UTF_8);
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }

    /** Python {@code int(value or 0)}. */
    private static long intOrZero(Object value) {
        if (value == null || Boolean.FALSE.equals(value) || "".equals(value)) {
            return 0L;
        }
        if (value instanceof Boolean flag) {
            return flag ? 1L : 0L;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString().strip());
    }

    /** Python {@code ==} across int widths. */
    private static boolean pyEq(Object left, Object right) {
        if (left instanceof Number a && right instanceof Number b
                && !(left instanceof Double || left instanceof Float || right instanceof Double
                || right instanceof Float)) {
            return a.longValue() == b.longValue();
        }
        return Objects.equals(left, right);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isEmpty();
    }
}
