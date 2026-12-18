/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.managerconfigpush.Endpoint;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.TrustManagerFactory;

/**
 * Port of tests/unit_tests/manager/test_a2a_gateway_transport.py: the Manager-to-Gateway transport safety gate of
 * {@code gateway_request} for A2A credential replacement (network policy, DNS pinning, TLS hostname verification).
 *
 * <p>Python swaps {@code httpx.AsyncClient} for a {@code MockTransport}; the Java {@link Client} has no transport
 * seam, so the requests go to local HTTP/HTTPS servers instead: the policy check runs on the real target address
 * and the test {@link A2aDiscovery} then pins the connection to {@code 127.0.0.1} (the address actually dialled is
 * the only thing changed; Host header, SNI and certificate verification still use the original host). Python's
 * {@code httpx.AsyncClient(verify=trust)} becomes an override of {@link Client#tlsContext()}, and the patched
 * {@code getaddrinfo} an override of {@link A2aDiscovery#resolve(String, int)} that records host and port.
 *
 * @since 2026-12-18
 */
class A2aGatewayTransportTest {
    private static final String OUTBOUND_PATH = "/api/v1/a2a-outbound-templates";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Tls mainTls;

    private static Tls wrongTls;

    private final List<Received> received = Collections.synchronizedList(new ArrayList<>());

    private final List<String> serverNames = Collections.synchronizedList(new ArrayList<>());

    private final List<Map.Entry<String, String>> validatedTargets = new ArrayList<>();

    private final List<String> resolvedHosts = new ArrayList<>();

    private final List<Integer> resolvedPorts = new ArrayList<>();

    private final AtomicReference<String> endpointUrl = new AtomicReference<>();

    private HttpServer httpServer;

    private HttpsServer httpsServer;

    private SSLContext clientContext;

    private Client client;

    /** One request seen by a local Gateway stand-in. */
    private record Received(String method, String path, String host, Map<String, Object> json) {
    }

    /** Self-signed TLS material for a local HTTPS server. */
    private record Tls(KeyPair keyPair, X509Certificate cert) {
        static Tls create(String commonName, List<GeneralName> sans) throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            X500Name name = new X500Name("CN=" + commonName);
            Instant now = Instant.now();
            JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name,
                    BigInteger.valueOf(now.toEpochMilli()), Date.from(now.minus(Duration.ofMinutes(1))),
                    Date.from(now.plus(Duration.ofDays(1))), name, keyPair.getPublic());
            builder.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(sans.toArray(new GeneralName[0])));
            X509Certificate cert = new JcaX509CertificateConverter().getCertificate(
                    builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keyPair.getPrivate())));
            return new Tls(keyPair, cert);
        }

        SSLContext serverContext() throws GeneralSecurityException, IOException {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry("server", keyPair.getPrivate(), new char[0], new X509Certificate[] {cert});
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(store, new char[0]);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(kmf.getKeyManagers(), null, null);
            return context;
        }
    }

    /** {@code _validate_target} with a fake resolver; the validated target is then dialled on loopback. */
    private final class TestDiscovery extends A2aDiscovery {
        private final Map<String, String> dns;

        private final boolean bypassPolicy;

        @SuppressWarnings("unchecked")
        TestDiscovery(Map<String, String> dns, boolean bypassPolicy) {
            super(null, null, mock(ObjectProvider.class));
            this.dns = dns;
            this.bypassPolicy = bypassPolicy;
        }

        @Override
        protected InetAddress[] resolve(String hostname, int port) throws UnknownHostException {
            resolvedHosts.add(hostname);
            resolvedPorts.add(port);
            return InetAddress.getAllByName(dns.getOrDefault(hostname, hostname));
        }

        @Override
        public Map.Entry<String, String> validateTarget(String url, boolean allowHttp, boolean allowPrivateNetwork,
                boolean allowPublicHttp) {
            if (bypassPolicy) {
                // Python test_pinned_transport_verifies_original_tls_hostname replaces _validate_target: the policy
                // boundary is tested separately; loopback is only the TLS fixture.
                return Map.entry("gateway.test", "127.0.0.1");
            }
            Map.Entry<String, String> target = super.validateTarget(url, allowHttp, allowPrivateNetwork,
                    allowPublicHttp);
            validatedTargets.add(target);
            return Map.entry(target.getKey(), "127.0.0.1");
        }
    }

    @BeforeAll
    static void createCertificates() throws Exception {
        mainTls = Tls.create("gateway.test", List.of(
                new GeneralName(GeneralName.dNSName, "gateway.test"),
                new GeneralName(GeneralName.dNSName, "gateway.internal"),
                new GeneralName(GeneralName.iPAddress, "8.8.8.8"),
                new GeneralName(GeneralName.iPAddress, "10.0.0.8"),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
        wrongTls = Tls.create("wrong.test", List.of(new GeneralName(GeneralName.dNSName, "wrong.test")));
    }

    @BeforeEach
    void setUp() throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("main", mainTls.cert());
        trust.setCertificateEntry("wrong", wrongTls.cert());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        // Python passes verify=<trust store> to httpx.AsyncClient; the Java client takes it through tlsContext().
        clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);

        httpServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpServer.createContext("/", this::respond);
        httpServer.start();
        startHttps(mainTls);
    }

    @AfterEach
    void tearDown() {
        httpServer.stop(0);
        httpsServer.stop(0);
    }

    private void startHttps(Tls tls) throws GeneralSecurityException, IOException {
        if (httpsServer != null) {
            httpsServer.stop(0);
        }
        httpsServer = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        httpsServer.setHttpsConfigurator(new HttpsConfigurator(tls.serverContext()) {
            @Override
            public void configure(HttpsParameters params) {
                SSLParameters parameters = getSSLContext().getDefaultSSLParameters();
                parameters.setSNIMatchers(List.of(new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                    @Override
                    public boolean matches(SNIServerName serverName) {
                        serverNames.add(new SNIHostName(serverName.getEncoded()).getAsciiName());
                        return true;
                    }
                }));
                params.setSSLParameters(parameters);
            }
        });
        httpsServer.createContext("/", this::respond);
        httpsServer.start();
    }

    private void respond(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        Map<String, Object> json = body.length == 0 ? Map.of()
                : MAPPER.readValue(body, new TypeReference<Map<String, Object>>() { });
        received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Host"), json));
        byte[] out = "{\"data\": {\"result\": \"ok\"}}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, out.length);
        exchange.getResponseBody().write(out);
        exchange.close();
    }

    @SuppressWarnings("unchecked")
    private Client client(A2aDiscovery discovery) {
        Endpoint endpoint = mock(Endpoint.class);
        when(endpoint.requireGatewayEndpoint(anyString())).thenAnswer(invocation -> endpointUrl.get());
        ObjectProvider<A2aDiscovery> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(discovery);
        return new Client(mock(Settings.class), mock(DevMode.class), mock(Db.class), endpoint, provider) {
            @Override
            protected SSLContext tlsContext() {
                return clientContext;
            }
        };
    }

    private static Map<String, Object> replacePayload(Map<String, Object> policy) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("credential", Map.of("operation", "replace", "value", "secret"));
        if (policy != null) {
            payload.put("data", Map.of("network_policy", policy));
        }
        return payload;
    }

    @Test
    void gatewayRequest_credentialReplaceOverHttp_requiresHttps() {
        // Given
        endpointUrl.set("http://gateway.internal:8188");
        client = client(new TestDiscovery(Map.of(), false));

        // When / Then
        assertThatThrownBy(() -> client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, replacePayload(null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("network access settings");
        assertThat(received).isEmpty();
    }

    @Test
    void gatewayRequest_credentialClear_doesNotRequireHttps() {
        // Given
        endpointUrl.set("http://127.0.0.1:" + httpServer.getAddress().getPort());
        client = client(new TestDiscovery(Map.of(), false));

        // When
        Map<String, Object> result = client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH,
                Map.of("credential", Map.of("operation", "clear")));

        // Then
        assertThat(received).singleElement().satisfies(r -> {
            assertThat(r.json().get("credential")).isEqualTo(Map.of("operation", "clear"));
            assertThat(r.method()).isEqualTo("POST");
        });
        assertThat(result).containsEntry("success_flag", true).containsEntry("result", "ok")
                .containsEntry("transport", "http");
        assertThat(validatedTargets).isEmpty();
    }

    @Test
    void gatewayRequest_credentialKeep_doesNotRequireHttps() {
        // Given
        endpointUrl.set("http://127.0.0.1:" + httpServer.getAddress().getPort());
        client = client(new TestDiscovery(Map.of(), false));

        // When
        client.gatewayRequest("gateway-1", "PATCH", OUTBOUND_PATH + "/agent-1",
                Map.of("template_name", "renamed", "credential", Map.of("operation", "keep")));

        // Then
        assertThat(received).singleElement().satisfies(r -> {
            assertThat(r.json().get("credential")).isEqualTo(Map.of("operation", "keep"));
            assertThat(r.method()).isEqualTo("PATCH");
            assertThat(r.path()).isEqualTo(OUTBOUND_PATH + "/agent-1");
        });
    }

    @Test
    void gatewayRequest_unpinnedHttps_usesInjectedTrustStore() {
        // Given an HTTPS Gateway whose self-signed certificate is trusted only by the injected trust store
        int port = httpsServer.getAddress().getPort();
        endpointUrl.set("https://127.0.0.1:" + port);
        client = client(new TestDiscovery(Map.of(), false));

        // When a request without a credential replacement (no DNS pin) is pushed
        client.gatewayRequest("gateway-1", "PATCH", OUTBOUND_PATH + "/agent-1",
                Map.of("credential", Map.of("operation", "keep")));

        // Then it went through the HTTP client built on the injected context (Python verify=trust)
        assertThat(received).singleElement().satisfies(r -> assertThat(r.host()).isEqualTo("127.0.0.1:" + port));
        assertThat(validatedTargets).isEmpty();
    }

    static Stream<Arguments> networkPolicyCases() {
        List<boolean[]> flags = List.of(new boolean[] {false, false, false}, new boolean[] {true, true, false},
                new boolean[] {true, false, true}, new boolean[] {false, true, true}, new boolean[] {true, true, true});
        List<Arguments> out = new ArrayList<>();
        for (String host : List.of("10.0.0.8", "8.8.8.8", "127.0.0.1", "169.254.169.254", "100.64.0.1")) {
            for (String scheme : List.of("http", "https")) {
                for (boolean[] flag : flags) {
                    for (String method : List.of("POST", "PATCH")) {
                        out.add(Arguments.of(host, scheme, flag[0], flag[1], flag[2], method));
                    }
                }
            }
        }
        return out.stream();
    }

    @ParameterizedTest(name = "{1}://{0} http={2} private={3} publicHttp={4} {5}")
    @MethodSource("networkPolicyCases")
    void gatewayRequest_credentialSync_enforcesNetworkPolicy(String host, String scheme, boolean allowHttp,
            boolean allowPrivateNetwork, boolean allowPublicHttp, String method) {
        // Given
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("allow_http", allowHttp);
        policy.put("allow_private_network", allowPrivateNetwork);
        policy.put("allow_public_http", allowPublicHttp);
        boolean allowed = ("8.8.8.8".equals(host) || ("10.0.0.8".equals(host) && allowPrivateNetwork))
                && ("https".equals(scheme) || (allowHttp && (!"8.8.8.8".equals(host) || allowPublicHttp)));
        int port = "https".equals(scheme) ? httpsServer.getAddress().getPort() : httpServer.getAddress().getPort();
        endpointUrl.set(scheme + "://" + host + ":" + port);
        client = client(new TestDiscovery(Map.of(), false));

        // When / Then
        if (allowed) {
            client.gatewayRequest("gateway-1", method, OUTBOUND_PATH, replacePayload(policy));
            assertThat(received).singleElement().satisfies(r -> {
                assertThat(r.method()).isEqualTo(method);
                assertThat(r.host()).isEqualTo(host + ":" + port);
            });
            assertThat(validatedTargets).containsExactly(Map.entry(host, host));
        } else {
            assertThatThrownBy(() -> client.gatewayRequest("gateway-1", method, OUTBOUND_PATH,
                    replacePayload(policy)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("network access settings");
            assertThat(received).isEmpty();
        }
    }

    @Test
    void gatewayRequest_credentialSync_pinsValidatedDnsAddress() {
        // Given: gateway.internal resolves to a private address and private networks are allowed
        int port = httpsServer.getAddress().getPort();
        endpointUrl.set("https://gateway.internal:" + port);
        client = client(new TestDiscovery(Map.of("gateway.internal", "10.0.0.8"), false));
        Map<String, Object> payload = replacePayload(Map.of("allow_private_network", true));

        // When
        client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, payload);

        // Then: the connection is pinned to the validated address; Host and SNI keep the original name
        assertThat(validatedTargets).containsExactly(Map.entry("gateway.internal", "10.0.0.8"));
        assertThat(resolvedHosts).containsExactly("gateway.internal");
        assertThat(resolvedPorts).containsExactly(port);
        assertThat(received).singleElement().satisfies(r -> assertThat(r.host())
                .isEqualTo("gateway.internal:" + port));
        assertThat(serverNames).containsExactly("gateway.internal");
    }

    static Stream<Arguments> explicitBoundaryCases() {
        return Stream.of(
                Arguments.of("HTTPS://10.0.0.8", Map.of(), false, List.of(443)),
                Arguments.of("HTTPS://10.0.0.8", Map.of("allow_private_network", true), true, List.of(443)),
                Arguments.of("HTTP://10.0.0.8", Map.of("allow_private_network", true), false, List.of()),
                Arguments.of("HTTP://10.0.0.8", Map.of("allow_private_network", true, "allow_http", true), true,
                        List.of(80)),
                Arguments.of("https://[fd00::1]", Map.of("allow_private_network", true), false, List.of(443)),
                Arguments.of("https://[::1]", Map.of("allow_private_network", true), false, List.of(443)),
                Arguments.of("https://10.0.0.8:8443", Map.of("allow_private_network", true), true, List.of(8443)),
                Arguments.of("http://10.0.0.8:8188", Map.of("allow_private_network", true, "allow_http", true), true,
                        List.of(8188)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("explicitBoundaryCases")
    void validateTarget_explicitBoundaries_matchPython(String url, Map<String, Boolean> policy, boolean allowed,
            List<Integer> ports) {
        // Given
        TestDiscovery discovery = new TestDiscovery(Map.of(), false);
        boolean allowHttp = policy.getOrDefault("allow_http", false);
        boolean allowPrivate = policy.getOrDefault("allow_private_network", false);

        // When / Then: getaddrinfo receives the explicit port or the scheme default (none when HTTP is refused first)
        if (allowed) {
            discovery.validateTarget(url, allowHttp, allowPrivate, false);
        } else {
            assertThatThrownBy(() -> discovery.validateTarget(url, allowHttp, allowPrivate, false))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(resolvedPorts).isEqualTo(ports);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gateway.test", "wrong.test"})
    void gatewayRequest_pinnedTransport_verifiesOriginalTlsHostname(String certificateHost) throws Exception {
        // Given: an HTTPS Gateway whose certificate is issued for certificateHost
        startHttps("gateway.test".equals(certificateHost) ? mainTls : wrongTls);
        int port = httpsServer.getAddress().getPort();
        endpointUrl.set("https://gateway.test:" + port);
        client = client(new TestDiscovery(Map.of(), true));
        Map<String, Object> payload = Map.of("credential", Map.of("operation", "replace", "value", "test-token"));

        // When / Then
        if ("gateway.test".equals(certificateHost)) {
            client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, payload);
            assertThat(received).singleElement().satisfies(r -> assertThat(r.host())
                    .isEqualTo("gateway.test:" + port));
        } else {
            assertThatThrownBy(() -> client.gatewayRequest("gateway-1", "POST", OUTBOUND_PATH, payload))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageStartingWith("gateway HTTP push failed cluster_id='gateway-1' url=https://gateway.test:")
                    .hasRootCauseInstanceOf(CertificateException.class);
            assertThat(received).isEmpty();
        }
        assertThat(serverNames).containsExactly("gateway.test");
    }
}
