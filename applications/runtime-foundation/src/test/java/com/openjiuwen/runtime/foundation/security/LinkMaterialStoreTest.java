/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

/**
 * Port of foundation/tests/unit_tests/test_link_material_store.py (SQLite variant; the optional real
 * MySQL/PostgreSQL parametrisations need dedicated local databases and are not ported).
 *
 * @since 2026-12-18
 */
class LinkMaterialStoreTest {
    private static final Map<String, String> ENDPOINTS = endpoints();
    private static final Map<String, List<String>> SANS =
            Map.of("agentserver", List.of("*.agents.test.svc.cluster.local", "127.0.0.1"));

    @TempDir
    Path tmp;

    private DataSource engine;
    private final LinkMaterialStore store = new LinkMaterialStore();

    private static Map<String, String> endpoints() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("gateway", "127.0.0.1:28775");
        out.put("runtime", "127.0.0.1:28091");
        return out;
    }

    @BeforeEach
    void certificateEngine() {
        DriverManagerDataSource source = new DriverManagerDataSource("jdbc:sqlite:" + tmp.resolve("certs.db"));
        source.setDriverClassName("org.sqlite.JDBC");
        engine = source;
    }

    @Test
    void validateBundle_tenCalendarYears_noRenewOnValidation() {
        // Given
        OffsetDateTime now = OffsetDateTime.of(2024, 2, 29, 12, 1, 0, 0, ZoneOffset.UTC);
        // Then
        assertThat(LinkCertificateBundle.tenYearExpiry(now))
                .isEqualTo(OffsetDateTime.of(2034, 2, 28, 12, 1, 0, 0, ZoneOffset.UTC));
        // Given a bundle
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("one", ENDPOINTS, SANS);
        String before = PyJson.dumps(bundle, true);
        // When
        Map<String, Object> summary = LinkCertificateBundle.validateBundle(bundle);
        // Then
        assertThat(PyJson.dumps(bundle, true)).isEqualTo(before);
        assertThat(PyCompat.asMap(summary.get("roles")).keySet())
                .isEqualTo(Set.of("gateway", "runtime", "agentserver", "manager", "web-server"));
        assertThat(PyJson.dumps(summary, false)).doesNotContain("PRIVATE KEY");
        assertThat(PyJson.dumps(bundle, false)).doesNotContain("ca.key");
    }

    @Test
    void ensure_afterDispose_reusesGeneratedDeploymentId() throws Exception {
        // Given
        LinkMaterialStore.Ensured first = store.ensure(engine, ENDPOINTS, SANS, false);
        assertThat(first.reused()).isFalse();
        // When
        LinkMaterialStore.Ensured again = store.ensure(engine, ENDPOINTS, SANS, false);
        // Then
        assertThat(again.reused()).isTrue();
        assertThat(PyCompat.eq(first.bundle(), again.bundle())).isTrue();
        assertThat(new JdbcTemplate(engine).queryForObject("SELECT COUNT(*) FROM link_binding_state", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void ensure_concurrentInitialization_usesOneWinner() throws Exception {
        // Given DDL done separately; contenders race the first INSERT
        store.migrate(engine);
        List<LinkMaterialStore.Ensured> results = new CopyOnWriteArrayList<>();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Thread thread = new Thread(() -> {
                try {
                    results.add(store.ensure(engine, ENDPOINTS, null, false));
                } catch (Exception exc) {
                    errors.add(exc);
                }
            }, "ensure-contender-" + i);
            threads.add(thread);
            thread.start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        // Then
        assertThat(errors).isEmpty();
        assertThat(results.stream().filter(r -> !r.reused()).count()).isEqualTo(1);
        for (LinkMaterialStore.Ensured result : results) {
            assertThat(PyCompat.eq(result.bundle(), results.get(0).bundle())).isTrue();
        }
    }

    @Test
    void ensure_existingSecretWithoutRecord_neverRegenerates() {
        assertThatThrownBy(() -> store.ensure(engine, ENDPOINTS, null, true))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("authoritative database binding");
    }

    @Test
    void ensure_endpointOrSanChanges_rejected() throws Exception {
        // Given
        store.ensure(engine, ENDPOINTS, SANS, false);
        // When / Then
        assertThatThrownBy(() -> store.ensure(engine, Map.of("gateway", "changed:8775"), null, false))
                .isInstanceOf(LinkProfileError.class);
        assertThatThrownBy(() -> store.ensure(engine, ENDPOINTS, Map.of("runtime", List.of("new.example")), false))
                .isInstanceOf(LinkProfileError.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "version", "partial", "pending", "epoch"})
    void ensure_invalidStoredState_failsClosed(String mutation) throws Exception {
        // Given
        Map<String, Object> bundle = store.ensure(engine, ENDPOINTS, null, false).bundle();
        store.migrate(engine);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("current", bundle);
        JdbcTemplate jdbc = new JdbcTemplate(engine);
        // When
        switch (mutation) {
            case "revoked":
                jdbc.update("UPDATE link_binding_state SET status = ?", "revoked");
                break;
            case "version":
                jdbc.update("UPDATE link_binding_state SET material_schema_version = ?", 99);
                break;
            case "epoch":
                jdbc.update("UPDATE link_binding_state SET material_epoch = ?", 2);
                break;
            case "partial":
                PyCompat.asMap(PyCompat.asMap(bundle.get("materials")).get("runtime")).remove("tls.key");
                jdbc.update("UPDATE link_binding_state SET certificate_materials = ?", PyJson.dumps(envelope, false));
                break;
            default:
                envelope.put("operation", Map.of("type", "rotate", "phase", "prepared"));
                jdbc.update("UPDATE link_binding_state SET certificate_materials = ?", PyJson.dumps(envelope, false));
                break;
        }
        // Then
        assertThatThrownBy(() -> store.ensure(engine, ENDPOINTS, null, false)).isInstanceOf(LinkProfileError.class);
    }

    @Test
    void migrate_incrementalSchemaExtension_preservesOtherTablesAndPublicBinding() throws Exception {
        // Given the public application projection existing before mTLS is enabled
        List<LinkBindingColumn> publicColumns = new ArrayList<>();
        for (LinkBindingColumn column : LinkMaterialStore.definition()) {
            if (!LinkMaterialStore.MIGRATABLE_COLUMNS.containsKey(column.name())) {
                publicColumns.add(column);
            }
        }
        LinkMaterialStore.createTable(engine, publicColumns);
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("existing", ENDPOINTS, null);
        Map<String, Object> values = store.publicValues(bundle, "gateway");
        values.keySet().removeIf(LinkMaterialStore.MIGRATABLE_COLUMNS::containsKey);
        values.put("created_at", values.get("updated_at"));
        JdbcTemplate jdbc = new JdbcTemplate(engine);
        List<String> names = new ArrayList<>(values.keySet());
        List<Object> args = new ArrayList<>();
        for (String name : names) {
            Object value = values.get(name);
            args.add(value instanceof java.time.LocalDateTime ? Timestamp.valueOf((java.time.LocalDateTime) value)
                    : value);
        }
        jdbc.update("INSERT INTO link_binding_state (" + String.join(", ", names) + ") VALUES ("
                + String.join(", ", Collections.nCopies(names.size(), "?")) + ")", args.toArray());
        jdbc.execute("CREATE TABLE gateway_sign_keypair (id INTEGER PRIMARY KEY, marker VARCHAR(32))");
        jdbc.execute("INSERT INTO gateway_sign_keypair VALUES (1, 'unrelated-untouched')");
        // When
        store.migrate(engine);
        Set<String> migrated = store.migrate(engine);
        // Then
        assertThat(migrated).contains("data");
        assertThatThrownBy(() -> store.ensure(engine, ENDPOINTS, null, false))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("no recoverable bundle");
        assertThat(jdbc.queryForObject("SELECT marker FROM gateway_sign_keypair", String.class))
                .isEqualTo("unrelated-untouched");
        assertThat(jdbc.queryForObject("SELECT mtls_binding_id FROM link_binding_state", String.class))
                .isEqualTo(bundle.get("mtls_binding_id"));
    }

    @Test
    void syncRuntime_persistsOnlyPublicState() throws Exception {
        // Given
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("one", ENDPOINTS, null);
        // When
        store.syncRuntime(engine, bundle, "agentserver-tls");
        store.syncRuntime(engine, bundle, "agentserver-tls");
        store.migrate(engine);
        Map<String, Object> row = new JdbcTemplate(engine).queryForMap("SELECT * FROM link_binding_state");
        // Then
        assertThat(row.get("certificate_materials")).isNull();
        assertThat(PyCompat.eq(row.get("material_epoch"), bundle.get("mtls_binding_epoch"))).isTrue();
        assertThatThrownBy(() -> store.syncRuntime(engine, LinkCertificateBundle.issueBundle("other", ENDPOINTS, null),
                "other")).isInstanceOf(LinkProfileError.class).hasMessageContaining("Runtime binding conflicts");
    }

    /** DataSource proxy recording every SQL statement text (SQLAlchemy before_cursor_execute). */
    private static DataSource capturing(DataSource delegate, List<String> statements) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> {
                    Object result = invoke(method, delegate, arguments);
                    if ("getConnection".equals(method.getName())) {
                        Connection connection = (Connection) result;
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(),
                                new Class<?>[] {Connection.class}, (p, m, a) -> {
                                    if (m.getName().startsWith("prepare") && a != null && a[0] instanceof String) {
                                        statements.add(((String) a[0]).toLowerCase(java.util.Locale.ROOT));
                                    }
                                    return invoke(m, connection, a);
                                });
                    }
                    return result;
                });
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] arguments)
            throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (InvocationTargetException exc) {
            throw exc.getCause();
        }
    }

    @Test
    void assertManagedState_higherProfileEpoch_rejectedWithoutReadingKey() throws Exception {
        // Given
        Map<String, Object> bundle = store.ensure(engine, ENDPOINTS, null, false).bundle();
        List<String> statements = new CopyOnWriteArrayList<>();
        DataSource db = capturing(engine, statements);
        Map<String, Object> summary = LinkCertificateBundle.validateBundle(bundle);
        String fp = (String) PyCompat.asMap(PyCompat.asMap(summary.get("roles")).get("gateway")).get("fingerprint");
        MTLSDeploymentIdentity identity = new MTLSDeploymentIdentity((String) bundle.get("mtls_deployment_id"),
                (String) bundle.get("mtls_binding_id"), 1);
        // When / Then
        assertThat(store.assertManagedState(Optional.of(db), "gateway", identity, fp, true)).isTrue();
        assertThat(statements).noneMatch(s -> s.startsWith("select") && s.contains("certificate_materials"));
        MTLSDeploymentIdentity higher = new MTLSDeploymentIdentity(identity.mtlsDeploymentId(),
                identity.mtlsBindingId(), 2);
        assertThatThrownBy(() -> store.assertManagedState(Optional.of(db), "gateway", higher, fp, true))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("database-authorized");
        Path path = LinkCertificateBundle.materializeRole(bundle, "gateway", tmp.resolve("gateway"));
        assertThat(LinkProfile.load(path.toString(), null, LinkMtlsHelpers.env(Map.of())).mtlsBindingEpoch())
                .isEqualTo(1);
    }

    @Test
    void validateBundle_wrongKeyOrExpiry_rejected() {
        // Given
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("one", ENDPOINTS, null);
        Map<String, Object> bad = PyCompat.asMap(PyCompat.JSON.convertValue(bundle, Map.class));
        Map<String, Object> materials = PyCompat.asMap(bad.get("materials"));
        Object gatewayKey = PyCompat.asMap(materials.get("gateway")).get("tls.key");
        PyCompat.asMap(materials.get("runtime")).put("tls.key", gatewayKey);
        // When / Then
        assertThatThrownBy(() -> LinkCertificateBundle.validateBundle(bad))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("do not match");
        assertThatThrownBy(() -> LinkCertificateBundle.validateBundle(bundle,
                OffsetDateTime.of(2040, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC), null, null))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("not currently valid");
    }
}
