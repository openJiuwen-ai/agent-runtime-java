/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.runtime.foundation.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;

/**
 * Port of foundation/tests/unit_tests/test_link_profile.py: real local TLS sockets; no Kubernetes,
 * Manager or mocked TLS validation.
 *
 * @since 2026-12-18
 */
class LinkProfileTest {
    private static final Function<String, String> NO_ENV = LinkMtlsHelpers.env(Map.of());

    @TempDir
    Path tmp;

    private Path bundle;

    @BeforeEach
    void provisionBundle() throws IOException {
        bundle = tmp.resolve("bundle");
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("gateway", "127.0.0.1:8775");
        endpoints.put("runtime", "127.0.0.1:8091");
        endpoints.put("agentserver", "127.0.0.1:8766");
        LinkMtlsHelpers.provision(bundle, "test-deployment", endpoints);
    }

    private LinkProfile profile(String role) {
        return LinkProfile.load(bundle.resolve(role).resolve("profile.json").toString(), null, NO_ENV);
    }

    private LinkProfile profile(String role, Function<String, String> env) {
        return LinkProfile.load(bundle.resolve(role).resolve("profile.json").toString(), null, env);
    }

    private static void update(LinkProfile p, String key, Object value) throws IOException {
        Map<String, Object> data = new LinkedHashMap<>(PyCompat.asMap(PyCompat.loads(Files.readString(p.path()))));
        data.put(key, value);
        LinkMtlsHelpers.atomicJson(p.path(), data);
    }

    @ParameterizedTest
    @CsvSource({
        "link://runtime/api/session/route?x=1, https://127.0.0.1:8091/api/session/route?x=1",
        "http://127.0.0.1:8091/api/session/route, https://127.0.0.1:8091/api/session/route",
        "127.0.0.1:8091, https://127.0.0.1:8091",
        "https://customer.example:9000/x, https://customer.example:9000/x",
    })
    void endpoint_managedEndpoint_upgradedToHttps(String url, String expected) {
        // Given a gateway profile with a declared runtime endpoint
        LinkProfile gateway = profile("gateway");
        // When / Then
        assertThat(gateway.endpoint(url, "runtime")).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "http://customer.example:9000/x",
        "http://127.0.0.1:8092",
        "http://user:password@127.0.0.1:8091",
        "https://127.0.0.1:8091/#fragment",
        "link://gateway",
        "ws://127.0.0.1:8091",
        "127.0.0.1:8092",
    })
    void endpoint_externalPlaintextOrAmbiguous_rejected(String url) {
        // Given
        LinkProfile gateway = profile("gateway");
        // When / Then
        assertThatThrownBy(() -> gateway.endpoint(url, "runtime")).isInstanceOf(LinkProfileError.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"runtime.default.svc:8091", "[::1]:8091"})
    void endpoint_dnsAndIpv6BareAuthorities_accepted(String authority) throws IOException {
        // Given a profile declaring the authority
        LinkProfile p = profile("gateway");
        update(p, "endpoints", Map.of("runtime", authority));
        // When / Then
        assertThat(p.endpoint(authority, "runtime")).isEqualTo("https://" + authority);
    }

    @Test
    void endpoint_managedService_acceptsOnlyLocalKubernetesNames() throws IOException {
        // Given a namespace and cluster domain
        Map<String, String> vars = new HashMap<>();
        vars.put("POD_NAMESPACE", "tenant-a");
        vars.put("AGENT_RUNTIME_LINK_MTLS_CLUSTER_DOMAIN", "test.local");
        LinkProfile p = profile("manager", LinkMtlsHelpers.env(vars));
        update(p, "endpoints", Map.of("gateway", "gateway:19000"));
        // When / Then
        for (String name : List.of("gateway", "gateway.tenant-a", "gateway.tenant-a.svc",
                "gateway.tenant-a.svc.test.local")) {
            assertThat(p.endpoint("http://" + name + ":19000/path", "gateway"))
                    .isEqualTo("https://" + name + ":19000/path");
        }
        for (String endpoint : List.of("gateway.tenant-b:19000", "gateway.tenant-a.svc.other.local:19000",
                "gateway.tenant-a:8775")) {
            assertThatThrownBy(() -> p.endpoint("http://" + endpoint, "gateway"))
                    .isInstanceOf(LinkProfileError.class);
        }
    }

    @Test
    void provision_materialPermissions_privateAndNoIssuerKey() throws IOException {
        // Given the provisioned bundle
        List<Path> files = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(bundle)) {
            walk.forEach(files::add);
        }
        // Then
        assertThat(files).noneMatch(p -> p.getFileName().toString().equals("ca.key"));
        Set<PosixFilePermission> owner = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        for (Path p : files) {
            String name = p.getFileName().toString();
            if (name.equals("tls.key") || name.equals("profile.json")) {
                assertThat(Files.getPosixFilePermissions(p)).isEqualTo(owner);
            }
        }
        assertThatThrownBy(() -> LinkMtlsHelpers.provision(bundle, "other", Map.of()))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("already exists");
    }

    @Test
    void load_roleMismatch_rejected() {
        // Given
        LinkProfile p = profile("gateway");
        // When / Then
        assertThatThrownBy(() -> LinkProfile.load(p.path().toString(), Set.of("runtime"), NO_ENV))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("role");
    }

    @Test
    void headers_changedEpochOrRevocation_rechecked() throws IOException {
        // Given
        LinkProfile p = profile("gateway");
        // When the epoch changes
        update(p, "mtls_binding_epoch", 2);
        // Then
        assertThatThrownBy(p::headers).isInstanceOf(LinkProfileError.class).hasMessageContaining("restart");
        // When revoked
        update(p, "mtls_binding_epoch", 1);
        update(p, "status", "revoked");
        // Then
        assertThatThrownBy(p::headers).isInstanceOf(LinkProfileError.class).hasMessageContaining("not active");
    }

    @Test
    void load_externalMaterialOverrideConflict_rejected() {
        // Given a conflicting CA override
        Function<String, String> env = LinkMtlsHelpers.env(Map.of("JIUWENSWARM_LINK_MTLS_CA_FILE", "/old/ca.crt"));
        // When / Then
        assertThatThrownBy(() -> profile("gateway", env)).isInstanceOf(LinkProfileError.class)
                .hasMessageContaining("conflicts");
    }

    @Test
    void load_malformedMaterial_validationError() throws IOException {
        // Given
        LinkProfile p = profile("gateway");
        update(p, "tls", List.of());
        // When / Then
        assertThatThrownBy(() -> LinkProfile.load(p.path().toString(), null, NO_ENV))
                .isInstanceOf(LinkProfileError.class).hasMessageContaining("TLS file references");
    }

    // ------------------------------------------------------------------ real TLS sockets

    /** Minimal HTTPS server equivalent to the guarded FastAPI app of the Python test. */
    private static final class GuardedServer implements AutoCloseable {
        private final HttpsServer server;
        private final AtomicInteger accepted = new AtomicInteger();

        GuardedServer(LinkProfile p) throws IOException {
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            SSLContext context = p.serverSslContext();
            server.setHttpsConfigurator(new HttpsConfigurator(context) {
                @Override
                public void configure(HttpsParameters params) {
                    params.setSSLParameters(LinkProfile.serverSslParameters());
                }
            });
            server.createContext("/", exchange -> {
                HttpsExchange https = (HttpsExchange) exchange;
                Map<String, Object> scope = new HashMap<>();
                scope.put("path", exchange.getRequestURI().getPath());
                scope = PeerCertificateH11Protocol.withPeer(scope,
                        PeerCertificateH11Protocol.peerCertificate(https.getSSLSession()).orElse(null));
                Map<String, String> headers = new HashMap<>();
                exchange.getRequestHeaders().forEach((k, v) -> headers.put(k, v.get(0)));
                try (InputStream in = exchange.getRequestBody()) {
                    in.readAllBytes();
                }
                byte[] body;
                int status;
                try {
                    p.authorize(scope, headers);
                    status = 200;
                    String path = exchange.getRequestURI().getPath();
                    if ("/probe".equals(path)) {
                        accepted.incrementAndGet();
                    }
                    body = "/stream".equals(path)
                            ? "event: accepted\ndata: {}\n\nevent: final\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8)
                            : "{\"ok\": true}".getBytes(StandardCharsets.UTF_8);
                } catch (LinkProfileError exc) {
                    status = 403;
                    body = ("{\"error\": \"" + exc.getMessage() + "\"}").getBytes(StandardCharsets.UTF_8);
                }
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            });
            server.start();
        }

        String url(String path) {
            return "https://127.0.0.1:" + server.getAddress().getPort() + path;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static HttpRequest get(String url, Map<String, String> headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).GET();
        headers.forEach(builder::header);
        return builder.build();
    }

    private static HttpRequest post(String url, Map<String, String> headers, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(builder::header);
        return builder.build();
    }

    private static int status(PinnedAsyncTransport transport, HttpRequest request) throws Exception {
        return transport.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    void authorize_actualTlsRolesPinsHeadersStreamAndRevocation_enforced() throws Exception {
        // Given runtime server and manager/gateway clients
        LinkProfile runtime = profile("runtime");
        LinkProfile manager = profile("manager");
        LinkProfile gateway = profile("gateway");
        try (GuardedServer server = new GuardedServer(runtime)) {
            PinnedAsyncTransport client = manager.clientTransport("runtime", null, null);
            // Then the manager may probe
            assertThat(status(client, get(server.url("/probe"), manager.headers()))).isEqualTo(200);
            // Same CA and correct headers, but wrong client role.
            HttpClient wrongRole = HttpClient.newBuilder().sslContext(runtime.sslContext())
                    .sslParameters(LinkProfile.clientSslParameters()).build();
            assertThat(wrongRole.send(get(server.url("/probe"), runtime.headers()),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
            assertThat(status(client, get(server.url("/probe"), Map.of()))).isEqualTo(403);
            HttpResponse<InputStream> stream = client.stream(get(server.url("/stream"), manager.headers()));
            assertThat(stream.statusCode()).isEqualTo(200);
            String body;
            try (InputStream in = stream.body()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            assertThat(body).contains("event: accepted").contains("event: final");
            PinnedAsyncTransport gw = gateway.clientTransport("runtime", null, null);
            for (String path : List.of("/api/session/route", "/api/session/rebind")) {
                assertThat(gw.send(post(server.url(path), gateway.headers(), ""),
                        HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            }
            assertThat(client.send(post(server.url("/api/session/rebind"), manager.headers(), ""),
                    HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
            // When the same-CA certificate loses its authorization WITHOUT a TLS restart
            Map<String, Object> peers = new LinkedHashMap<>(PyCompat.asMap(runtime.current().get("peers")));
            peers.remove("manager");
            update(runtime, "peers", peers);
            assertThat(status(client, get(server.url("/probe"), manager.headers()))).isEqualTo(403);
            peers.put("manager", PyCompat.asMap(manager.current().get("peers")).get("manager"));
            update(runtime, "peers", peers);
            assertThat(status(client, get(server.url("/probe"), manager.headers()))).isEqualTo(200);
            update(runtime, "status", "revoked");
            assertThat(status(client, get(server.url("/probe"), manager.headers()))).isEqualTo(403);
        }
    }

    @Test
    void send_serverPinCheckedBeforeHttpBody_rejectedWithoutDelivery() throws Exception {
        // Given
        LinkProfile runtime = profile("runtime");
        LinkProfile manager = profile("manager");
        try (GuardedServer server = new GuardedServer(runtime)) {
            PinnedAsyncTransport wrong = manager.clientTransport("gateway", null, null);
            // When / Then the runtime certificate is not the pinned gateway certificate
            assertThatThrownBy(() -> wrong.send(post(server.url("/probe"), manager.headers(), "must-not-send"),
                    HttpResponse.BodyHandlers.ofString()))
                    .isInstanceOf(LinkProfileError.class).hasMessageContaining("peer certificate");
            assertThat(server.accepted.get()).isZero();
            PinnedAsyncTransport right = manager.clientTransport("runtime", null, null);
            assertThat(status(right, post(server.url("/probe"), manager.headers(), ""))).isEqualTo(200);
            assertThat(server.accepted.get()).isEqualTo(1);
        }
    }

    @Test
    void send_instanceBindingPin_overridesProfileRolePin() throws Exception {
        // Given
        LinkProfile runtime = profile("runtime");
        LinkProfile manager = profile("manager");
        String expected = (String) ((List<?>) PyCompat.asMap(runtime.current().get("peers")).get("runtime")).get(0);
        try (GuardedServer server = new GuardedServer(runtime)) {
            // When / Then
            PinnedAsyncTransport pinned = manager.clientTransport("runtime", Set.of(expected), null);
            assertThat(status(pinned, get(server.url("/probe"), manager.headers()))).isEqualTo(200);
            PinnedAsyncTransport other = manager.clientTransport("runtime", Set.of("0".repeat(64)), null);
            assertThatThrownBy(() -> status(other, get(server.url("/probe"), manager.headers())))
                    .isInstanceOf(LinkProfileError.class).hasMessageContaining("instance binding");
        }
    }

    @Test
    void send_missingCertificateOrWrongHostname_rejected() throws Exception {
        // Given
        LinkProfile runtime = profile("runtime");
        LinkProfile manager = profile("manager");
        try (GuardedServer server = new GuardedServer(runtime)) {
            SSLContext trustOnly = SSLContext.getInstance("TLS");
            trustOnly.init(null, new javax.net.ssl.TrustManager[] {
                TlsMaterial.trustManager(Path.of(runtime.caFile()))}, null);
            HttpClient noCert = HttpClient.newBuilder().sslContext(trustOnly)
                    .sslParameters(LinkProfile.clientSslParameters()).build();
            // When / Then no client certificate
            assertThatThrownBy(() -> noCert.send(get(server.url("/probe"), manager.headers()),
                    HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
            PinnedAsyncTransport client = manager.clientTransport("runtime", null, null);
            // When / Then wrong host name
            assertThatThrownBy(() -> status(client, get(server.url("/probe").replace("127.0.0.1", "localhost"),
                    manager.headers()))).isInstanceOf(IOException.class);
            assertThat(status(client, get(server.url("/probe"), manager.headers()))).isEqualTo(200);
        }
    }
}
