/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.TableDefinition;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.MTLSDeploymentIdentity;

/**
 * Port of the binding-state tests of agent_runtime/tests/test_link_mtls.py: the local identity upsert never
 * stores the private key, epochs only move forward, revoked state needs a newer epoch, and off writes nothing.
 *
 * @since 2026-12-18
 */
class LinkBindingStateTest {
    private static final String CERT_PEM = "-----BEGIN CERTIFICATE-----\ncHVibGljIGNlcnRpZmljYXRl\n"
        + "-----END CERTIFICATE-----\n";

    @TempDir
    Path tmp;

    private final LinkBindingState state =
        new LinkBindingState(Clock.fixed(Instant.parse("2026-12-18T00:00:00Z"), ZoneOffset.UTC));

    /** In-memory DB keyed by service_role, like the Python {@code _DB} fake. */
    private static final class FakeDb implements DbHandler {
        private final Map<String, Map<String, Object>> rows = new LinkedHashMap<>();

        @Override
        public void connect() {
            // In-memory fake: nothing to connect.
        }

        @Override
        public void disconnect() {
            // In-memory fake: nothing to release.
        }

        @Override
        public void initTable(TableDefinition tableDef) {
            // In-memory fake: tables are implicit.
        }

        @Override
        public Map<String, Object> create(String tableName, Map<String, ?> data) {
            assertThat(tableName).isEqualTo(LinkBindingState.LINK_BINDING_STATE_TABLE);
            Map<String, Object> row = new LinkedHashMap<>(data);
            rows.put((String) data.get("service_role"), row);
            return new LinkedHashMap<>(row);
        }

        @Override
        public Optional<Map<String, Object>> get(String tableName, Map<String, ?> filters) {
            assertThat(tableName).isEqualTo(LinkBindingState.LINK_BINDING_STATE_TABLE);
            Map<String, Object> row = rows.get((String) filters.get("service_role"));
            return row == null ? Optional.empty() : Optional.of(new LinkedHashMap<>(row));
        }

        @Override
        public Optional<Map<String, Object>> update(String tableName, Map<String, ?> filters, Map<String, ?> data) {
            assertThat(tableName).isEqualTo(LinkBindingState.LINK_BINDING_STATE_TABLE);
            Map<String, Object> row = rows.get((String) filters.get("service_role"));
            row.putAll(data);
            return Optional.of(new LinkedHashMap<>(row));
        }

        @Override
        public boolean delete(String tableName, Map<String, ?> filters) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<Map<String, Object>> listRecords(String tableName, Map<String, ?> filters, int limit,
            int offset) {
            throw new UnsupportedOperationException();
        }

        @Override
        public long countRecords(String tableName, Map<String, ?> filters) {
            return rows.size();
        }
    }

    @Test
    void syncLocalLinkBindingState_upsert_excludesPrivateKeyAndGuardsEpochs() throws IOException {
        // Given public certificate material and an enforced identity
        Path cert = tmp.resolve("tls.crt");
        Path ca = tmp.resolve("ca.crt");
        Files.writeString(cert, CERT_PEM, StandardCharsets.UTF_8);
        Files.writeString(ca, "public ca", StandardCharsets.UTF_8);
        LinkMTLSConfig config = new LinkMTLSConfig(LinkMTLSMode.ENFORCE, null, ca.toString(), cert.toString(),
            "/run/secrets/runtime/tls.key", new MTLSDeploymentIdentity("deployment-1", "binding-1", 1),
            "agentserver-tls", LinkMtls.DEFAULT_HEADLESS_SERVICE, LinkMtls.DEFAULT_CLUSTER_DOMAIN,
            LinkMtls.DEFAULT_MOUNT_DIR);
        FakeDb db = new FakeDb();

        // When the first sync creates the row
        state.syncLocalLinkBindingState(db, config);
        // Then only the key reference is stored, never the key itself
        Map<String, Object> row = db.rows.get(LinkBindingState.LOCAL_SERVICE_ROLE);
        assertThat(row).containsEntry("private_key_ref", "/run/secrets/runtime/tls.key")
            .doesNotContainKey("private_key")
            .containsEntry("local_cert_pem", CERT_PEM)
            .containsEntry("peer_trust_bundle_pem", "public ca")
            .containsEntry("data", null)
            .containsEntry("protocol_version", "0.0.1")
            .containsEntry("status", "active")
            .containsEntry("agentserver_secret_ref", "agentserver-tls")
            .containsEntry("local_cert_fingerprint", config.certFingerprint());

        // When a newer epoch syncs
        LinkMTLSConfig updated = config.withIdentity(new MTLSDeploymentIdentity("deployment-1", "binding-1", 2));
        state.syncLocalLinkBindingState(db, updated);
        // Then the row is updated in place
        assertThat(db.rows.get(LinkBindingState.LOCAL_SERVICE_ROLE)).containsEntry("mtls_binding_epoch", 2);
        assertThat(db.rows).hasSize(1);

        // When the old epoch syncs again it is rejected and nothing changes
        assertThatThrownBy(() -> state.syncLocalLinkBindingState(db, config))
            .isInstanceOf(LinkProfileError.class).hasMessageContaining("older than persisted");
        assertThat(db.rows.get(LinkBindingState.LOCAL_SERVICE_ROLE)).containsEntry("mtls_binding_epoch", 2);

        // When the state was revoked, the same epoch cannot reactivate it
        db.rows.get(LinkBindingState.LOCAL_SERVICE_ROLE).put("status", "revoked");
        assertThatThrownBy(() -> state.syncLocalLinkBindingState(db, updated))
            .isInstanceOf(LinkProfileError.class).hasMessageContaining("newer binding epoch");
        assertThat(db.rows.get(LinkBindingState.LOCAL_SERVICE_ROLE)).containsEntry("status", "revoked");
    }

    @Test
    void syncLocalLinkBindingState_off_writesNothing() {
        // Given
        FakeDb db = new FakeDb();
        // When / Then
        assertThat(state.syncLocalLinkBindingState(db, new LinkMTLSConfig(LinkMTLSMode.OFF))).isEmpty();
        assertThat(db.rows).isEmpty();
    }

    @Test
    void syncLocalLinkBindingState_observeWithoutMaterial_writesNothing() {
        // Given observe without identity (incomplete preflight)
        FakeDb db = new FakeDb();
        // When / Then no half identity record is written
        assertThat(state.syncLocalLinkBindingState(db, new LinkMTLSConfig(LinkMTLSMode.OBSERVE))).isEmpty();
        assertThat(db.rows).isEmpty();
    }

    @Test
    void tableDefinition_pythonSchema() {
        TableDefinition def = LinkBindingState.LINK_BINDING_STATE_TABLE_DEF;
        assertThat(def.tableName()).isEqualTo("link_binding_state");
        assertThat(def.columns()).extracting(c -> c.getName()).containsExactly("service_role", "mtls_deployment_id",
            "mtls_binding_id", "protocol_version", "mtls_binding_epoch", "local_cert_pem", "local_cert_fingerprint",
            "private_key_ref", "peer_trust_bundle_pem", "agentserver_secret_ref", "status", "data", "created_at",
            "updated_at");
        assertThat(def.indexes()).extracting(i -> i.name()).containsExactly(
            "uq_link_binding_state_mtls_deployment_id", "uq_link_binding_state_mtls_binding_id",
            "ix_link_binding_state_status");
    }
}
