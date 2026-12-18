/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.core.instance.InstanceLinkBindingService;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.manager.server.models.LinkBindingModels;
import com.openjiuwen.manager.server.schemas.LinkBindingCreateBody;
import com.openjiuwen.manager.server.schemas.LinkBindingView;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.security.LinkCertificateBundle;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.foundation.security.LinkProfile;
import com.openjiuwen.runtime.foundation.security.LinkProfileError;
import com.openjiuwen.runtime.foundation.security.LinkProfileModule;
import com.openjiuwen.runtime.foundation.security.PinnedAsyncTransport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;

/**
 * Tests for {@link ManagerLinkMTLSConfig}.
 *
 * <p>Port of manager_server/tests/unit_tests/manager/test_link_profile_manager.py (the cases that exercise
 * {@code ManagerLinkMTLSConfig}) and of {@code test_manager_enforce_requires_service_identity} /
 * {@code test_manager_enforce_rejects_plain_http} from test_link_binding_service.py. The Python {@code _DB} fake is
 * replaced by a SQLite temp file; the Manager identity is a freshly issued certificate bundle materialised in a temp
 * directory and selected through {@code JIUWENSWARM_LINK_MTLS_PROFILE}.
 */
class ManagerLinkMTLSConfigTest {
    private static final String INSTANCE_TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();
    private static final String BINDING_TABLE = LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF.tableName();
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-02-03T04:05:06Z"), ZoneOffset.UTC);
    private static final String BINDING_ID_HEADER = "X-Jiuwenswarm-Mtls-Binding-Id";
    private static final String BINDING_EPOCH_HEADER = "X-Jiuwenswarm-Mtls-Binding-Epoch";

    @TempDir
    Path tmp;

    private final Map<String, String> env = new HashMap<>();
    private SQLiteHandler db;
    private ManagerLinkMTLSConfig manager;
    private Map<String, Object> bundle;

    @BeforeEach
    void setUp() throws IOException {
        bundle = LinkCertificateBundle.issueBundle("deployment-bootstrap-id",
                Map.of("gateway", "gateway:8775", "runtime", "runtime:8091"), null);
        Path profile = LinkCertificateBundle.materializeRole(bundle, "manager", tmp.resolve("identity-manager"));
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        env.put(LinkProfileModule.PROFILE_ENV, profile.toString());
        manager = ManagerLinkMTLSConfig.fromEnv(env::get);

        db = new SQLiteHandler(tmp.resolve("manager_ut.db").toString());
        db.initDatabase();
        db.connect();
        db.initTable(InstanceModels.INSTANCE_INFO_TABLE_DEF);
        db.initTable(LinkBindingModels.INSTANCE_LINK_BINDING_TABLE_DEF);
        addInstance("manager-row-a", "http://gateway:8775", "http://runtime:8091");
        addInstance("manager-row-b", "https://gateway-b.example:8775", "https://runtime-b.example:8091");
    }

    @AfterEach
    void tearDown() {
        db.disconnect();
    }

    private void addInstance(String clusterId, String gatewayHost, String runtimeHost) {
        OffsetDateTime now = OffsetDateTime.now(CLOCK);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cluster_id", clusterId);
        row.put("cluster_name", clusterId);
        row.put("gateway_host", gatewayHost);
        row.put("runtime_host", runtimeHost);
        row.put("created_by", "ut");
        row.put("created_at", now);
        row.put("updated_at", now);
        db.create(INSTANCE_TABLE, row);
    }

    private void moveInstance(String clusterId, String gatewayHost, String runtimeHost) {
        db.update(INSTANCE_TABLE, Map.of("cluster_id", clusterId),
                Map.of("gateway_host", gatewayHost, "runtime_host", runtimeHost));
    }

    private Map<String, String> profileHeaders() {
        return Map.of(BINDING_ID_HEADER, manager.profile().mtlsBindingId(),
                BINDING_EPOCH_HEADER, Integer.toString(manager.profile().mtlsBindingEpoch()));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> expectedFingerprints(ManagerLinkTarget target) throws ReflectiveOperationException {
        PinnedAsyncTransport transport = (PinnedAsyncTransport) target.clientKwargs().get("transport");
        Field field = PinnedAsyncTransport.class.getDeclaredField("expectedFingerprints");
        field.setAccessible(true);
        return (Set<String>) field.get(transport);
    }

    @Test
    void bindingHeaders_missingRow_adoptsProfileWithoutChangingInstanceId() {
        // Given an enforce-mode Manager profile and an unbound instance row
        // When the binding headers are requested
        Map<String, String> headers = manager.bindingHeaders(db, "manager-row-a");

        // Then the deployment profile was adopted for that business instance ID
        assertThat(headers).isEqualTo(profileHeaders());
        assertThat(db.get(BINDING_TABLE, Map.of("cluster_id", "manager-row-a"))).isPresent();
        assertThat(manager.resolveEndpoint("http://runtime:8091", "runtime")).isEqualTo("https://runtime:8091");
        assertThatThrownBy(() -> manager.bindingHeaders(db, "somebody-else"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("instance not found");
    }

    @Test
    void target_existingLocalServiceAliases_adoptsProfile() {
        // Given namespaced aliases of the profile endpoints
        env.put("POD_NAMESPACE", "tenant-a");
        manager = ManagerLinkMTLSConfig.fromEnv(env::get);
        moveInstance("manager-row-a", "http://gateway.tenant-a:8775", "http://runtime.tenant-a.svc:8091");

        // When resolving the gateway target
        ManagerLinkTarget target = manager.target(db, "manager-row-a", "gateway", "http://gateway.tenant-a:8775");

        // Then the endpoint is upgraded to https and the binding keys are canonical
        assertThat(target.endpoint()).isEqualTo("https://gateway.tenant-a:8775");
        Map<String, Object> binding = db.get(BINDING_TABLE, Map.of("cluster_id", "manager-row-a")).orElseThrow();
        assertThat(binding.get("mtls_gateway_active_key")).isEqualTo("gateway:8775");
        assertThat(binding.get("mtls_runtime_active_key")).isEqualTo("runtime:8091");
    }

    @Test
    void target_oneManagerIdentity_selectsIndependentInstanceBindings() throws ReflectiveOperationException {
        // Given the adopted profile binding for row A and an explicit binding for row B
        manager.bindingHeaders(db, "manager-row-a");
        new InstanceLinkBindingService(db, CLOCK).bind("manager-row-b", new LinkBindingCreateBody("binding-b", 7L,
                "gateway-b.example:8775", "runtime-b.example:8091",
                LinkProfileModule.certFingerprint(manager.profile().certFile()), "b".repeat(64), "c".repeat(64),
                "d".repeat(64), "profile://ca", "admin", null));

        // When resolving both gateway targets
        ManagerLinkTarget first = manager.target(db, "manager-row-a", "gateway", "http://gateway:8775");
        ManagerLinkTarget second = manager.target(db, "manager-row-b", "gateway", "https://gateway-b.example:8775");

        // Then each target carries its own binding headers and pins its own gateway fingerprint
        assertThat(first.headers()).isEqualTo(profileHeaders());
        assertThat(second.headers()).isEqualTo(Map.of(BINDING_ID_HEADER, "binding-b", BINDING_EPOCH_HEADER, "7"));
        @SuppressWarnings("unchecked")
        Map<String, Object> peers = (Map<String, Object>) manager.profile().current().get("peers");
        assertThat(expectedFingerprints(first)).containsExactly((String) ((List<?>) peers.get("gateway")).get(0));
        assertThat(expectedFingerprints(second)).containsExactly("b".repeat(64));
    }

    @Test
    void bindingHeaders_afterDatabaseUnbind_noActiveBindingButCertificateStays() {
        // Given an adopted binding that is then unbound in the database
        manager.bindingHeaders(db, "manager-row-a");
        Map.Entry<LinkBindingView, Boolean> unbound = new InstanceLinkBindingService(db, CLOCK)
                .unbind("manager-row-a", "admin");

        // When / Then the binding is gone but the Manager service certificate is still active
        assertThat(unbound.getKey().status()).isEqualTo("unbound");
        assertThat(unbound.getValue()).isTrue();
        assertThat(manager.profile().current().get("status")).isEqualTo("active");
        assertThatThrownBy(() -> manager.bindingHeaders(db, "manager-row-a"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("no active");
    }

    @Test
    void bindingHeaders_instanceEndpointWithPath_rejectsAutomaticAdoption() {
        // Given an instance whose gateway endpoint has a path
        moveInstance("manager-row-a", "http://gateway:8775/unexpected", "http://runtime:8091");

        // When / Then automatic adoption is refused
        assertThatThrownBy(() -> manager.bindingHeaders(db, "manager-row-a"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("gateway_host does not match");
    }

    @Test
    void bindingHeaders_nonHttpInstanceEndpoint_rejectsAutomaticAdoption() {
        // Given an instance whose gateway endpoint uses ftp
        moveInstance("manager-row-a", "ftp://gateway:8775", "http://runtime:8091");

        // When / Then automatic adoption is refused
        assertThatThrownBy(() -> manager.bindingHeaders(db, "manager-row-a"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("gateway_host does not match");
    }

    @Test
    void target_nonManagementRole_rejected() {
        // Given / When / Then only gateway and runtime targets are allowed
        assertThatThrownBy(() -> manager.target(db, "manager-row-a", "agentserver", "https://agentserver:8766"))
                .isInstanceOf(LinkProfileError.class).hasMessage("Manager target role must be gateway or runtime");
    }

    @Test
    void target_differentEndpoint_mustMatchBoundInstanceEndpoint() {
        // Given an adopted binding
        manager.bindingHeaders(db, "manager-row-a");

        // When / Then a different gateway endpoint is rejected
        assertThatThrownBy(() -> manager.target(db, "manager-row-a", "gateway", "https://different-gateway:8775"))
                .isInstanceOf(LinkProfileError.class)
                .hasMessage("gateway endpoint does not match the active mTLS link binding");
    }

    @Test
    void target_unsupportedOrMissingTrustBundle_rejected() throws IOException {
        // Given an adopted binding whose trust bundle reference is changed
        manager.bindingHeaders(db, "manager-row-a");
        Map<String, Object> filter = Map.of("cluster_id", "manager-row-a");

        // When / Then a secret:// reference and a missing file are refused, an existing absolute file is used
        db.update(BINDING_TABLE, filter, Map.of("trust_bundle_ref", "secret://ns/ca"));
        assertThatThrownBy(() -> manager.target(db, "manager-row-a", "gateway", "http://gateway:8775"))
                .isInstanceOf(LinkProfileError.class)
                .hasMessage("unsupported trust bundle reference; mount it and use file:///absolute/path");
        db.update(BINDING_TABLE, filter, Map.of("trust_bundle_ref", "file://" + tmp.resolve("missing.pem")));
        assertThatThrownBy(() -> manager.target(db, "manager-row-a", "gateway", "http://gateway:8775"))
                .isInstanceOf(LinkProfileError.class).hasMessage("binding trust bundle file is unavailable");
        Path bundle = Files.copy(Path.of(manager.profile().caFile()), tmp.resolve("bundle.pem"));
        db.update(BINDING_TABLE, filter, Map.of("trust_bundle_ref", "file://" + bundle));
        assertThat(manager.target(db, "manager-row-a", "gateway", "http://gateway:8775").headers())
                .isEqualTo(profileHeaders());
    }

    @Test
    void bindingHeaders_enforceWithoutProfile_requiresServiceIdentity() {
        // Given an enforce config without a pinned profile and a bound instance
        new InstanceLinkBindingService(db, CLOCK).bind("manager-row-a", new LinkBindingCreateBody("binding-a", 1L,
                "gateway:8775", "runtime:8091", "a".repeat(64), "b".repeat(64), "c".repeat(64), "d".repeat(64),
                "secret://namespace/link-ca", "admin", null));
        ManagerLinkMTLSConfig config = new ManagerLinkMTLSConfig(LinkMTLSMode.ENFORCE);

        // When / Then the binding headers cannot be produced
        assertThatThrownBy(() -> config.bindingHeaders(db, "manager-row-a"))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("pinned manager profile");
        assertThatThrownBy(() -> config.bindingHeaders(null, "manager-row-a"))
                .isInstanceOf(LinkProfileError.class).hasMessage("binding database is required in enforce mode");
        assertThatThrownBy(() -> manager.bindingHeaders(db, "  "))
                .isInstanceOf(LinkProfileError.class).hasMessage("cluster_id is required");
    }

    @Test
    void requireSecureUrl_enforcePlainHttp_rejected() {
        // Given an enforce config
        ManagerLinkMTLSConfig config = new ManagerLinkMTLSConfig(LinkMTLSMode.ENFORCE);

        // When / Then plain http is refused with the Python message
        assertThatThrownBy(() -> config.requireSecureUrl("http://runtime:8091", "Runtime"))
                .isInstanceOf(LinkProfileError.class)
                .hasMessage("Runtime must use https:// when JIUWENSWARM_LINK_MTLS_MODE=enforce: 'http://runtime:8091'");
        config.requireSecureUrl("HTTPS://runtime:8091", "Runtime");
    }

    @Test
    void fromEnv_offObserveAndInvalidModes_followPythonRules() {
        // Given / When / Then an unset mode is off, with no client options or headers
        ManagerLinkMTLSConfig off = ManagerLinkMTLSConfig.fromEnv(name -> null);
        assertThat(off.mode()).isEqualTo(LinkMTLSMode.OFF);
        assertThat(off.clientKwargs("gateway")).isEmpty();
        assertThat(off.healthClientKwargs()).isEmpty();
        assertThat(off.bindingHeaders(null, "x")).isEmpty();
        assertThat(off.target(null, "x", "gateway", "http://gw:1")).isEqualTo(
                new ManagerLinkTarget("http://gw:1", Map.of(), Map.of()));
        assertThat(LinkMtls.httpxVerify(off)).isNotNull();

        // and an invalid mode raises
        assertThatThrownBy(() -> ManagerLinkMTLSConfig.fromEnv(Map.of("JIUWENSWARM_LINK_MTLS_MODE", "ENFORCE")::get))
                .isInstanceOf(LinkProfileError.class).hasMessage("invalid link mTLS mode");

        // and observe keeps no profile, even with a valid identity, while a missing identity only warns
        env.put("JIUWENSWARM_LINK_MTLS_MODE", " observe ");
        ManagerLinkMTLSConfig observe = ManagerLinkMTLSConfig.fromEnv(env::get);
        assertThat(observe.mode()).isEqualTo(LinkMTLSMode.OBSERVE);
        assertThat(observe.profile()).isNull();
        env.put(LinkProfileModule.PROFILE_ENV, tmp.resolve("missing/profile.json").toString());
        assertThat(ManagerLinkMTLSConfig.fromEnv(env::get).profile()).isNull();

        // and enforce with a missing identity raises
        env.put("JIUWENSWARM_LINK_MTLS_MODE", "enforce");
        assertThatThrownBy(() -> ManagerLinkMTLSConfig.fromEnv(env::get))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("link identity is not installed");
    }

    @Test
    void fromEnv_enforceWithIdentity_exposesProfileMaterial() {
        // Given / When the enforce config loaded in setUp
        // Then the profile files are exposed and the client TLS context can be built
        assertThat(manager.enforced()).isTrue();
        assertThat(manager.caFile()).isEqualTo(manager.profile().caFile());
        assertThat(manager.certFile()).isEqualTo(manager.profile().certFile());
        assertThat(manager.keyFile()).isEqualTo(manager.profile().keyFile());
        assertThat(manager.clientSslContext()).isPresent();
        assertThat(manager.healthClientKwargs()).containsOnlyKeys("verify");
        assertThat(manager.clientKwargs("gateway")).containsOnlyKeys("transport");
    }
    @Test
    void clientSslContext_socketsEnginesAndDefaults_tls12MinimumAndHostnameCheck() throws IOException {
        // Given the enforce-mode client context (Python minimum_version=TLSv1_2, check_hostname=True)
        SSLContext context = manager.clientSslContext().orElseThrow();

        // When sockets, engines and default parameters are taken from it
        List<SSLParameters> all = new ArrayList<>();
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket()) {
            all.add(socket.getSSLParameters());
            assertThat(socket.getEnabledProtocols()).containsExactly("TLSv1.3", "TLSv1.2");
        }
        all.add(context.createSSLEngine("gateway", 8775).getSSLParameters());
        all.add(context.createSSLEngine().getSSLParameters());
        all.add(context.getDefaultSSLParameters());

        // Then every one enables exactly TLS 1.3/1.2 and RFC 2818 host name verification
        assertThat(all).allSatisfy(parameters -> {
            assertThat(parameters.getProtocols()).containsExactly("TLSv1.3", "TLSv1.2");
            assertThat(parameters.getEndpointIdentificationAlgorithm()).isEqualTo("HTTPS");
        });
        assertThat(LinkMtls.httpxVerify(manager)).isInstanceOf(LinkMtlsClientContext.class);
    }

    @Test
    void clientSslContext_peerCertificateForOtherHost_handshakeFails() throws Exception {
        // Given a loopback gateway serving the bundle's gateway certificate (SAN "gateway") with client auth
        LinkProfile gateway = LinkProfile.load(LinkCertificateBundle.materializeRole(bundle, "gateway",
                tmp.resolve("identity-gateway")).toString());
        SSLContext context = manager.clientSslContext().orElseThrow();
        try (TlsLoopbackServer server = new TlsLoopbackServer()) {
            server.start(gateway.serverSslContext(), LinkProfile.serverSslParameters());

            // When the client connects by the certificate's name, and then by a name the certificate lacks
            try (SSLSocket ok = (SSLSocket) context.getSocketFactory().createSocket(
                    connect(server.port()), "gateway", server.port(), true)) {
                ok.startHandshake();
                assertThat(ok.getSession().getProtocol()).isIn("TLSv1.3", "TLSv1.2");
            }
            Socket wrongRaw = connect(server.port());
            try (SSLSocket wrong = (SSLSocket) context.getSocketFactory().createSocket(
                    wrongRaw, "wrong.test", server.port(), true)) {
                // Then only the matching name passes: the context itself checks the host name
                assertThatThrownBy(wrong::startHandshake).isInstanceOf(SSLHandshakeException.class)
                        .hasRootCauseInstanceOf(CertificateException.class);
            }
        }
    }

    @Test
    void target_enforce_carriesPeerPinMatchingTransport() throws ReflectiveOperationException {
        // Given / When the adopted gateway target of row A
        ManagerLinkTarget target = manager.target(db, "manager-row-a", "gateway", "http://gateway:8775");

        // Then a peer pin with the same role, binding fingerprint and trust bundle accompanies the transport
        assertThat(target.clientKwargs()).containsOnlyKeys("transport", LinkMtlsPeerPin.CLIENT_KWARG);
        LinkMtlsPeerPin pin = (LinkMtlsPeerPin) target.clientKwargs().get(LinkMtlsPeerPin.CLIENT_KWARG);
        assertThat(pin.profile()).isSameAs(manager.profile());
        assertThat(pin.role()).isEqualTo("gateway");
        assertThat(pin.expectedFingerprints()).isEqualTo(expectedFingerprints(target));
        assertThat(pin.caFile()).isEqualTo(manager.profile().caFile());
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
        socket.setSoTimeout(5000);
        return socket;
    }
}
