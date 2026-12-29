/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.instance;

import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.module;
import static com.openjiuwen.manager.server.core.instance.InstanceTestSupport.row;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.manager.server.schemas.LinkBindingCreateBody;
import com.openjiuwen.manager.server.schemas.LinkBindingView;
import com.openjiuwen.manager.server.security.Keys;
import com.openjiuwen.manager.server.security.ManagerLinkMTLSConfig;
import com.openjiuwen.manager.server.security.ManagerLinkTarget;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.security.LinkCertificateBundle;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Tests of {@link InstanceLinkBindingService}. Ports tests/unit_tests/manager/test_link_binding_service.py over a
 * temporary SQLite database (the Python {@code _DB} fake keeps rows in dicts). The ManagerLinkMTLSConfig and
 * LinkBindingCreateBody cases of that file belong to security/link_mtls and schemas and are not ported here.
 * Also ports the binding-service cases of tests/unit_tests/manager/test_link_profile_manager.py (explicit bindings
 * against the installed deployment profile); the Manager profile is a freshly issued certificate bundle.
 *
 * @since 2026-12-18
 */
class InstanceLinkBindingServiceTest {
    private static final String INSTANCE_TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();
    private static final String BINDING_TABLE = LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-02-03T04:05:06Z"), ZoneOffset.UTC);

    @TempDir
    Path tmp;

    private DbHandler db;

    @BeforeEach
    void setUp() {
        db = InstanceTestSupport.openSqlite(tmp);
        addInstance("jid-a", "http://gateway-a:8775", "http://runtime-a:8091");
        addInstance("jid-b", "http://gateway-a:8775", "http://runtime-b:8091");
        addInstance("jid-c", "http://gateway-c:8775", "http://runtime-a:8091");
    }

    @AfterEach
    void tearDown() {
        db.disconnect();
    }

    private void addInstance(String clusterId, String gatewayHost, String runtimeHost) {
        module().createInstanceRow(db, row("cluster_id", clusterId, "cluster_name", clusterId,
                "gateway_host", gatewayHost, "runtime_host", runtimeHost, "created_by", "ut"));
    }

    private void moveInstance(String clusterId, String gatewayHost, String runtimeHost) {
        db.update(INSTANCE_TABLE, Map.of("cluster_id", clusterId),
                row("gateway_host", gatewayHost, "runtime_host", runtimeHost));
    }

    private static LinkBindingCreateBody body(String gateway, String runtime, String bindingId, long epoch) {
        return new LinkBindingCreateBody(bindingId, epoch, gateway, runtime, "a".repeat(64), "b".repeat(64),
                "c".repeat(64), "d".repeat(64), "secret://namespace/link-ca", "admin", null);
    }

    private static LinkBindingCreateBody body() {
        return body("gateway-a:8775", "runtime-a:8091", "binding-a", 1);
    }

    @Test
    void bind_identicalReplay_idempotentAndConflictingRebindRejected() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        LinkBindingView first = service.bind("jid-a", body());

        // When
        LinkBindingView replay = service.bind("jid-a", body());

        // Then
        assertThat(replay.mtlsBindingId()).isEqualTo(first.mtlsBindingId());
        assertThat(replay.mtlsBindingEpoch()).isEqualTo(1);
        assertThat(first.boundAt()).isEqualTo("2026-02-03T04:05:06Z");
        assertThat(first.managerCertFingerprint()).isEqualTo("a".repeat(64));
        assertThatThrownBy(() -> service.bind("jid-a", body("gateway-a:8775", "runtime-a:8091", "binding-new", 1)))
                .isInstanceOf(LinkBindingConflict.class).hasMessageContaining("already has");
    }

    @Test
    void bind_activeGatewayOrRuntime_cannotBindAnotherInstance() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        service.bind("jid-a", body());

        // When / Then
        assertThatThrownBy(() -> service.bind("jid-b", body("gateway-a:8775", "runtime-b:8091", "binding-b", 1)))
                .isInstanceOf(LinkBindingConflict.class).hasMessage("mtls_gateway is already actively bound");
        assertThatThrownBy(() -> service.bind("jid-c", body("gateway-c:8775", "runtime-a:8091", "binding-c", 1)))
                .isInstanceOf(LinkBindingConflict.class).hasMessage("mtls_runtime is already actively bound");
    }

    @Test
    void deleteInstanceRow_boundInstance_releasesBindingForReregistration() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        service.bind("jid-a", body());

        // When
        module(null, null, null, null, null, mock(Keys.class)).deleteInstanceRow(db, "jid-a");

        // Then
        assertThat(db.get(INSTANCE_TABLE, Map.of("cluster_id", "jid-a"))).isEmpty();
        assertThat(db.get(BINDING_TABLE, Map.of("cluster_id", "jid-a"))).isEmpty();
        addInstance("jid-new", "http://gateway-a:8775", "http://runtime-a:8091");
        assertThat(service.bind("jid-new", body()).mtlsBindingId()).isEqualTo("binding-a");
    }

    @Test
    void unbind_activeBinding_revokesEpochAndReleasesActiveKeys() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        LinkBindingView first = service.bind("jid-a", body());

        // When
        Map.Entry<LinkBindingView, Boolean> unbound = service.unbind("jid-a", "admin");

        // Then
        assertThat(unbound.getValue()).isTrue();
        assertThat(unbound.getKey().status()).isEqualTo("unbound");
        assertThat(unbound.getKey().mtlsBindingEpoch()).isEqualTo(first.mtlsBindingEpoch() + 1);
        LinkBindingView other = service.bind("jid-b", body("gateway-a:8775", "runtime-b:8091", "binding-b", 1));
        assertThat(other.status()).isEqualTo("bound");
        assertThat(other.mtlsBindingEpoch()).isEqualTo(1);

        moveInstance("jid-a", "http://gateway-new:8775", "http://runtime-new:8091");
        LinkBindingView rebound = service.bind("jid-a", body("gateway-new:8775", "runtime-new:8091",
                "binding-new", unbound.getKey().mtlsBindingEpoch() + 1));
        assertThat(rebound.mtlsBindingId()).isNotEqualTo(first.mtlsBindingId());
        assertThat(rebound.mtlsBindingEpoch()).isEqualTo(unbound.getKey().mtlsBindingEpoch() + 1);
    }

    @Test
    void unbind_repeated_idempotent() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        service.bind("jid-a", body());

        // When
        Map.Entry<LinkBindingView, Boolean> first = service.unbind("jid-a", "admin");
        Map.Entry<LinkBindingView, Boolean> replay = service.unbind("jid-a", "admin");

        // Then
        assertThat(first.getValue()).isTrue();
        assertThat(replay.getValue()).isFalse();
        assertThat(replay.getKey().mtlsBindingEpoch()).isEqualTo(first.getKey().mtlsBindingEpoch());
    }

    @Test
    void bind_rebindLostUpdate_optimisticEpochGuardRejects() {
        // Given
        DbHandler spyDb = spy(db);
        InstanceLinkBindingService service = new InstanceLinkBindingService(spyDb, CLOCK);
        service.bind("jid-a", body());
        service.unbind("jid-a", "admin");
        moveInstance("jid-a", "http://gateway-new:8775", "http://runtime-new:8091");
        doReturn(Optional.empty()).when(spyDb).update(eq(BINDING_TABLE),
                argThat(filters -> filters != null && filters.containsKey("mtls_binding_epoch")), anyMap());

        // When / Then
        assertThatThrownBy(() -> service.bind("jid-a", body("gateway-new:8775", "runtime-new:8091", "binding-new",
                3))).isInstanceOf(LinkBindingConflict.class).hasMessageContaining("changed concurrently");
        doCallRealMethod().when(spyDb).update(any(), anyMap(), anyMap());
    }

    @Test
    void bind_unknownInstance_rejected() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);

        // When / Then
        assertThatThrownBy(() -> service.bind("missing", body()))
                .isInstanceOf(NoSuchElementException.class).hasMessage("instance not found");
    }

    @Test
    void bind_endpointNotMatchingInstance_rejected() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);

        // When / Then
        assertThatThrownBy(() -> service.bind("jid-a", body("other-gateway:8775", "runtime-a:8091", "b", 1)))
                .isInstanceOf(LinkBindingConflict.class)
                .hasMessage("mTLS endpoint does not match instance gateway_host");
    }

    @Test
    void bind_endpointWithScheme_canonicalAndSchemeIndependent() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);

        // When
        LinkBindingView first = service.bind("jid-a", body("https://gateway-a:8775", "https://runtime-a:8091",
                "binding-a", 1));
        LinkBindingView replay = service.bind("jid-a", body());

        // Then
        assertThat(first.mtlsGatewayEndpoint()).isEqualTo("gateway-a:8775");
        assertThat(first.mtlsRuntimeEndpoint()).isEqualTo("runtime-a:8091");
        assertThat(replay.mtlsBindingId()).isEqualTo(first.mtlsBindingId());
    }

    @Test
    void endpointAuthority_variants_matchPythonUrlsplitRules() {
        // Given / When / Then
        assertThat(InstanceLinkBindingService.endpointAuthority("HTTP://Gateway-A:8775/")).isEqualTo("gateway-a:8775");
        assertThat(InstanceLinkBindingService.endpointAuthority("gateway-a:8775")).isEqualTo("gateway-a:8775");
        assertThat(InstanceLinkBindingService.endpointAuthority("gateway-a")).isEmpty();
        assertThat(InstanceLinkBindingService.endpointAuthority("http://gateway-a:8775/path")).isEmpty();
        assertThat(InstanceLinkBindingService.endpointAuthority("http://u:p@gateway-a:8775")).isEmpty();
        assertThat(InstanceLinkBindingService.endpointAuthority("ftp://gateway-a:8775")).isEmpty();
        assertThat(InstanceLinkBindingService.endpointAuthority("gateway-a:70000")).isEmpty();
        assertThat(InstanceLinkBindingService.endpointAuthority("[::1]:8775")).isEqualTo("[::1]:8775");
        assertThat(InstanceLinkBindingService.endpointAuthority(null)).isEmpty();
    }

    @Test
    void unbind_missingBinding_rejected() {
        // Given
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);

        // When / Then
        assertThatThrownBy(() -> service.unbind("jid-a", "admin"))
                .isInstanceOf(NoSuchElementException.class).hasMessage("link binding not found");
    }

    /** Python {@code manager} fixture: an enforce-mode Manager identity issued for gateway:8775/runtime:8091. */
    private ManagerLinkMTLSConfig managerConfig(String podNamespace) throws IOException {
        Map<String, Object> bundle = LinkCertificateBundle.issueBundle("deployment-bootstrap-id",
                Map.of("gateway", "gateway:8775", "runtime", "runtime:8091"), null);
        Path profile = LinkCertificateBundle.materializeRole(bundle, "manager", tmp.resolve("identity-manager"));
        Map<String, String> env = new HashMap<>();
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        env.put(LinkProfileModule.PROFILE_ENV, profile.toString());
        if (podNamespace != null) {
            env.put("POD_NAMESPACE", podNamespace);
        }
        addInstance("manager-row-a", "http://gateway:8775", "http://runtime:8091");
        addInstance("manager-row-b", "https://gateway-b.example:8775", "https://runtime-b.example:8091");
        return ManagerLinkMTLSConfig.fromEnv(env::get);
    }

    /** Python {@code _binding_request} of test_link_profile_manager.py. */
    private static LinkBindingCreateBody bindingRequest(ManagerLinkMTLSConfig manager, String bindingId,
            String gatewayEndpoint, String runtimeEndpoint) {
        return new LinkBindingCreateBody(bindingId, 1L, gatewayEndpoint, runtimeEndpoint,
                LinkProfileModule.certFingerprint(manager.profile().certFile()), "b".repeat(64), "c".repeat(64),
                "d".repeat(64), "profile://ca", "admin", null);
    }

    private Map<String, Object> binding(String clusterId) {
        return db.get(BINDING_TABLE, Map.of("cluster_id", clusterId)).orElseThrow();
    }

    private List<String> boundClusterIds() {
        return db.listRecords(BINDING_TABLE, Map.of()).stream()
                .map(r -> String.valueOf(r.get("cluster_id"))).sorted().toList();
    }

    @ParameterizedTest
    @CsvSource({
        "gateway.tenant-a:8775, runtime.tenant-b:8091, gateway",
        "gateway:19000, runtime.tenant-a.svc.cluster.local:8091, runtime",
    })
    void bind_explicitAliasOfAdoptedProfile_conflicts(String gatewayEndpoint, String runtimeEndpoint,
            String conflictingRole) throws IOException {
        // Given the deployment profile adopted for row A in namespace tenant-a
        ManagerLinkMTLSConfig manager = managerConfig("tenant-a");
        moveInstance("manager-row-b", gatewayEndpoint, runtimeEndpoint);
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        service.adoptDeploymentProfile("manager-row-a", manager.profile());
        LinkBindingCreateBody body = bindingRequest(manager, "binding-b", gatewayEndpoint, runtimeEndpoint);

        // When / Then an explicit binding of an alias of the adopted endpoints is rejected
        assertThatThrownBy(() -> service.bind("manager-row-b", body, manager.profile()))
                .isInstanceOf(LinkBindingConflict.class)
                .hasMessageMatching("mtls_" + conflictingRole + ".*already actively bound");
        assertThat(boundClusterIds()).containsExactly("manager-row-a");
    }

    @ParameterizedTest
    @ValueSource(strings = {"off", "enforce"})
    void adoptDeploymentProfile_explicitKeysFromBothVersions_respected(String initialMode) throws IOException {
        // Given an explicit binding of row B made while mTLS was off (no profile) or enforced (profile aliases)
        ManagerLinkMTLSConfig manager = managerConfig("tenant-a");
        String qualifiedGateway = "gateway.tenant-a.svc.cluster.local:8775";
        String qualifiedRuntime = "runtime.tenant-a:8091";
        moveInstance("manager-row-b", qualifiedGateway, qualifiedRuntime);
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        LinkBindingCreateBody body = bindingRequest(manager, "binding-b", qualifiedGateway, qualifiedRuntime);
        if ("off".equals(initialMode)) {
            Assumptions.assumeTrue(ManagerLinkMTLSConfig.fromEnv().profile() == null,
                    "the process environment must not pin a Manager profile");
            service.bind("manager-row-b", body);
        } else {
            service.bind("manager-row-b", body, manager.profile());
        }

        // When / Then adopting the profile for row A collides with the explicit gateway key
        assertThatThrownBy(() -> service.adoptDeploymentProfile("manager-row-a", manager.profile()))
                .isInstanceOf(LinkBindingConflict.class).hasMessageMatching("(?s).*gateway.*already actively bound");
        Map<String, Object> bound = binding("manager-row-b");
        assertThat(bound.get("mtls_gateway_active_key"))
                .isEqualTo("off".equals(initialMode) ? qualifiedGateway : "gateway:8775");
        assertThat(bound.get("mtls_gateway_endpoint")).isEqualTo(qualifiedGateway);
        assertThat(boundClusterIds()).containsExactly("manager-row-b");
    }

    @Test
    void bind_replayWithEquivalentLocalAlias_returnsSameBinding() throws IOException {
        // Given row A configured with a namespaced gateway alias of the profile endpoint
        ManagerLinkMTLSConfig manager = managerConfig("tenant-a");
        moveInstance("manager-row-a", "gateway.tenant-a:8775", "runtime:8091");
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        LinkBindingCreateBody body = bindingRequest(manager, "binding-a", "gateway:8775", "runtime:8091");

        // When binding, replaying through another alias and resolving the target
        LinkBindingView first = service.bind("manager-row-a", body, manager.profile());
        LinkBindingCreateBody aliasBody = new LinkBindingCreateBody(body.mtlsBindingId(), body.mtlsBindingEpoch(),
                "gateway.tenant-a.svc:8775", body.mtlsRuntimeEndpoint(), body.managerCertFingerprint(),
                body.gatewayCertFingerprint(), body.runtimeCertFingerprint(), body.agentserverCertFingerprint(),
                body.trustBundleRef(), body.updatedBy(), body.data());
        LinkBindingView replay = service.bind("manager-row-a", aliasBody, manager.profile());
        ManagerLinkTarget target = manager.target(db, "manager-row-a", "gateway",
                "http://gateway.tenant-a.svc:8775");

        // Then the stored endpoint is the instance's own authority and the replay is idempotent
        assertThat(first.mtlsGatewayEndpoint()).isEqualTo("gateway.tenant-a:8775");
        assertThat(replay).isEqualTo(first);
        assertThat(target.endpoint()).isEqualTo("https://gateway.tenant-a.svc:8775");
        assertThatThrownBy(() -> manager.target(db, "manager-row-a", "gateway", "https://gateway.tenant-b:8775"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("active mTLS link binding");
    }

    @Test
    void bind_otherNamespaceOrPort_notNormalisedToProfileKeys() throws IOException {
        // Given the profile adopted for row A and row B on another namespace / port
        ManagerLinkMTLSConfig manager = managerConfig("tenant-a");
        String gatewayEndpoint = "gateway.tenant-b:8775";
        String runtimeEndpoint = "runtime:19000";
        moveInstance("manager-row-b", gatewayEndpoint, runtimeEndpoint);
        InstanceLinkBindingService service = new InstanceLinkBindingService(db, CLOCK);
        service.adoptDeploymentProfile("manager-row-a", manager.profile());

        // When
        service.bind("manager-row-b", bindingRequest(manager, "binding-b", gatewayEndpoint, runtimeEndpoint),
                manager.profile());

        // Then the active keys are the endpoints themselves
        Map<String, Object> bound = binding("manager-row-b");
        assertThat(bound.get("mtls_gateway_active_key")).isEqualTo(gatewayEndpoint);
        assertThat(bound.get("mtls_runtime_active_key")).isEqualTo(runtimeEndpoint);
    }
}
