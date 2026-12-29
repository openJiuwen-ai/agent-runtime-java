/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static com.openjiuwen.manager.server.core.template.ServiceTemplateFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.infrastructure.Utils;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of the discovery cases of tests/unit_tests/manager/test_a2a_template_routers.py and
 * test_a2a_gateway_transport.py ({@code _normalize_url}, {@code _select_interface}, {@code _validate_target},
 * {@code _pinned_request}, {@code critical_identity}, candidates).
 *
 * <p>The Python tests patch {@code loop.getaddrinfo}; here {@link A2aDiscovery#resolve} is overridden. The HTTP
 * fetch runs against a local server by overriding {@code pinnedGet} to connect to it.
 *
 * @since 2026-12-18
 */
class A2aDiscoveryTest {
    @TempDir
    Path tmp;

    private SQLiteHandler handler;

    /** Discovery with a fake resolver (Python monkeypatch of getaddrinfo). */
    private static class FakeDnsDiscovery extends A2aDiscovery {
        private final Map<String, String> addresses = new HashMap<>();
        private final String fallback;
        private final List<String> resolved = new ArrayList<>();

        FakeDnsDiscovery(SQLiteHandler handler, String fallback) {
            super(handler, new A2ADiscoverySettingsService(handler), ServiceTemplateFixture.emptyProvider(Clock.class));
            this.fallback = fallback;
        }

        FakeDnsDiscovery map(String host, String address) {
            addresses.put(host, address);
            return this;
        }

        @Override
        protected InetAddress[] resolve(String hostname) throws UnknownHostException {
            resolved.add(hostname);
            return new InetAddress[] {InetAddress.getByName(addresses.getOrDefault(hostname, fallback))};
        }
    }

    @BeforeEach
    void setUp() {
        handler = ServiceTemplateFixture.newHandler(tmp);
    }

    @AfterEach
    void tearDown() {
        handler.disconnect();
    }

    @Test
    void selectInterface_legacyUrlWithoutProtocolVersion_cardInvalid() {
        // Given
        Map<String, Object> card = map("name", "Legacy Agent", "url", "https://agents.example.com/a2a",
                "preferredTransport", "JSONRPC");

        // When / Then
        assertThatThrownBy(() -> A2aDiscovery.selectInterface(card))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("CARD_INVALID"))
                .hasMessage("Agent Card has no compatible JSON-RPC interface");
    }

    @Test
    void selectInterface_versionlessCandidateFirst_skipsToVersionedInterface() {
        // Given
        Map<String, Object> card = map("name", "Compatible Agent", "supportedInterfaces", List.of(
                map("url", "https://agents.example.com/legacy", "protocolBinding", "JSONRPC"),
                map("url", "https://agents.example.com/a2a", "protocolBinding", "JSONRPC",
                        "protocolVersion", "1.0")));

        // When
        Map<String, String> selected = A2aDiscovery.selectInterface(card);

        // Then
        assertThat(selected).containsExactly(Map.entry("url", "https://agents.example.com/a2a"),
                Map.entry("protocol_binding", "JSONRPC"), Map.entry("protocol_version", "1.0"));
    }

    @Test
    void normalizeUrl_directCardUrl_sourceIsRootAndPathKept() {
        // Given / When
        List<String> normalized = A2aDiscovery.normalizeUrl("https://agents.example.com/custom/card.json", null);

        // Then
        assertThat(normalized).containsExactly("https://agents.example.com/",
                "/custom/card.json", "https://agents.example.com/custom/card.json");
    }

    @Test
    void normalizeUrl_explicitCardPathAndNonDefaultPort_joinedUnderSource() {
        // Given / When: an explicit (even empty) card path is joined under the source path
        List<String> normalized = A2aDiscovery.normalizeUrl("HTTPS://Agents.Example.com.:8443/base/", "");
        List<String> direct = A2aDiscovery.normalizeUrl("https://agents.example.com:8443/base/", null);
        List<String> defaultPort = A2aDiscovery.normalizeUrl("https://agents.example.com:443", null);

        // Then
        assertThat(normalized).containsExactly("https://agents.example.com:8443/base",
                "/.well-known/agent-card.json", "https://agents.example.com:8443/base/.well-known/agent-card.json");
        assertThat(direct).containsExactly("https://agents.example.com:8443/", "/base/",
                "https://agents.example.com:8443/base/");
        assertThat(defaultPort).containsExactly("https://agents.example.com/",
                "/.well-known/agent-card.json", "https://agents.example.com/.well-known/agent-card.json");
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example/card", "//evil.example/card", "../secret", "/cards/../secret",
        "/cards/%2e%2e/secret", "/card?target=other", "/card#x", "/a\\b"})
    void normalizeUrl_unsafeCardPath_discoveryUrlInvalid(String cardPath) {
        // Given / When / Then
        assertThatThrownBy(() -> A2aDiscovery.normalizeUrl("https://agents.example.com", cardPath))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_URL_INVALID"))
                .hasMessage("invalid Agent Card path");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ftp://agents.example.com", "https://user:pw@agents.example.com",
        "https://agents.example.com/?q=1", "https://agents.example.com/#f", "https://agents.example.com:99999",
        "https://agents.example.com:abc", "https://"})
    void normalizeUrl_invalidUrl_discoveryUrlInvalid(String url) {
        // Given / When / Then
        assertThatThrownBy(() -> A2aDiscovery.normalizeUrl(url, null))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_URL_INVALID"))
                .hasMessage("invalid discovery URL");
    }

    @Test
    void criticalIdentity_dirtySecuritySchemesAndProvider_tolerated() {
        // Given / When
        List<Object> identity = A2aDiscovery.criticalIdentity(
                map("securitySchemes", List.of("dirty"), "provider", "dirty"),
                map("url", "https://agents.example.com/a2a", "protocol_binding", "JSONRPC"));

        // Then
        assertThat(identity.get(0)).isEqualTo("https://agents.example.com/a2a");
        assertThat(identity.get(1)).isEqualTo("JSONRPC");
        assertThat(identity.get(2)).isEqualTo(List.of());
        assertThat(identity.get(3)).isEqualTo(List.of());
        assertThat(identity.get(4)).isNull();
        assertThat(identity.get(5)).isEqualTo(List.of());
    }

    @Test
    void criticalIdentity_sortedSchemesAndSignatures_collected() {
        // Given / When
        List<Object> identity = A2aDiscovery.criticalIdentity(
                map("securitySchemes", map("b", 1, "a", 2), "provider", map("url", "https://p"),
                        "securityRequirements", List.of(map("bearer", List.of())),
                        "signatures", List.of(map("protected", "h1"), "dirty")),
                map("url", "u", "protocol_binding", "jsonrpc"));

        // Then
        assertThat(identity).containsExactly("u", "JSONRPC", List.of(map("bearer", List.of())), List.of("a", "b"),
                "https://p", List.of("h1"));
    }

    @Test
    void validateTarget_linkLocalAddress_blockedAndPinnedRequestKeepsHost() {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, "169.254.169.254");

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget("https://agents.example.com/card.json", false, false,
                false))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_BLOCKED"))
                .hasMessage("target address is not allowed by network access policy");
        Map<String, String> pinned = A2aDiscovery.pinnedRequest("https://agents.example.com/card.json",
                "agents.example.com", "203.0.113.10");
        assertThat(pinned.get("url")).isEqualTo("https://203.0.113.10/card.json");
        assertThat(pinned.get("host_header")).isEqualTo("agents.example.com");
        assertThat(pinned.get("sni_hostname")).isEqualTo("agents.example.com");
        assertThat(A2aDiscovery.pinnedRequest("https://h:8443/c", "h", "fd00::1").get("url"))
                .isEqualTo("https://[fd00::1]:8443/c");
    }

    @ParameterizedTest
    @CsvSource({"localhost,127.0.0.1,http", "localhost,::1,http", "127.0.0.1,127.0.0.1,http",
        "127.0.0.2,127.0.0.2,http", "[::1],::1,http", "localhost,127.0.0.1,https", "localhost,::1,https",
        "127.0.0.1,127.0.0.1,https", "127.0.0.2,127.0.0.2,https", "[::1],::1,https"})
    void validateTarget_loopbackWithAllSwitches_alwaysRejected(String host, String address, String scheme) {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, address);

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget(scheme + "://" + host + ":19110/card.json", true, true,
                true))
                .isInstanceOf(A2ADiscoveryError.class)
                .hasMessage("target address is not allowed by network access policy");
    }

    @Test
    void validateTarget_allowHttpOnly_publicHttpStillRequiresHttps() {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, "8.8.8.8");

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget("http://agents.example.com/card.json", true, false, false))
                .isInstanceOf(A2ADiscoveryError.class)
                .hasMessage("discovery requires HTTPS");
        Map.Entry<String, String> target = discovery.validateTarget("http://agents.example.com/card.json", true,
                false, true);
        assertThat(target.getKey()).isEqualTo("agents.example.com");
        assertThat(target.getValue()).isEqualTo("8.8.8.8");
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.0.0.10", "172.16.0.10", "192.168.1.10"})
    void validateTarget_privateAddress_requiresPrivateSwitch(String privateAddress) {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, privateAddress);

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget("https://weather.internal:8080/card.json", true, false,
                true))
                .isInstanceOf(A2ADiscoveryError.class)
                .hasMessage("target address is not allowed by network access policy");
        Map.Entry<String, String> target = discovery.validateTarget("https://weather.internal:8080/card.json", false,
                true, false);
        assertThat(target.getKey()).isEqualTo("weather.internal");
        assertThat(target.getValue()).isEqualTo(privateAddress);
        assertThatThrownBy(() -> discovery.validateTarget("http://weather.internal:8080/card.json", false, true,
                false))
                .isInstanceOf(A2ADiscoveryError.class)
                .hasMessage("discovery requires HTTPS");
        assertThat(discovery.validateTarget("http://weather.internal:8080/card.json", true, true, false).getValue())
                .isEqualTo(privateAddress);
    }

    @ParameterizedTest
    @ValueSource(strings = {"169.254.169.254", "100.100.100.200"})
    void validateTarget_linkLocalOrCgnatWithPrivateSwitch_rejected(String address) {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, address);

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget("https://metadata.internal/card.json", false, true, false))
                .isInstanceOf(A2ADiscoveryError.class)
                .hasMessage("target address is not allowed by network access policy");
    }

    @ParameterizedTest
    @CsvSource({"HTTPS://10.0.0.8,false,false,false", "HTTPS://10.0.0.8,true,false,true",
        "HTTP://10.0.0.8,true,false,false", "HTTP://10.0.0.8,true,true,true", "https://[fd00::1],true,false,false",
        "https://[::1],true,false,false"})
    void validateTarget_explicitBoundaries_matchPolicy(String url, boolean allowPrivate, boolean allowHttp,
            boolean allowed) {
        // Given: the resolver echoes the literal host (Python getaddrinfo patch)
        A2aDiscovery discovery = new A2aDiscovery(handler, new A2ADiscoverySettingsService(handler),
                ServiceTemplateFixture.emptyProvider(Clock.class));

        // When / Then
        if (allowed) {
            assertThat(discovery.validateTarget(url, allowHttp, allowPrivate, false).getValue()).isEqualTo("10.0.0.8");
        } else {
            assertThatThrownBy(() -> discovery.validateTarget(url, allowHttp, allowPrivate, false))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void validateTarget_httpWithoutAllowHttp_rejectedBeforeResolution() {
        // Given
        FakeDnsDiscovery discovery = new FakeDnsDiscovery(handler, "10.0.0.8");

        // When / Then
        assertThatThrownBy(() -> discovery.validateTarget("http://agents.example.com/c", false, true, true))
                .hasMessage("discovery requires HTTPS");
        assertThat(discovery.resolved).isEmpty();
    }

    @Test
    void isGlobal_ipv6Addresses_followPythonIpaddress() throws UnknownHostException {
        // Given / When / Then
        assertThat(A2aDiscovery.isGlobal(InetAddress.getByName("2606:4700::1111"))).isTrue();
        assertThat(A2aDiscovery.isGlobal(InetAddress.getByName("fe80::1"))).isFalse();
        assertThat(A2aDiscovery.isGlobal(InetAddress.getByName("2001:db8::1"))).isFalse();
        assertThat(A2aDiscovery.formatAddress(InetAddress.getByName("2001:db8:0:0:1:0:0:1")))
                .isEqualTo("2001:db8::1:0:0:1");
        assertThat(A2aDiscovery.formatAddress(InetAddress.getByName("::1"))).isEqualTo("::1");
    }

    /** Serves {@code body} with {@code status} for every request; returns the server. */
    private static HttpServer serve(int status, byte[] body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            if (body.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        });
        server.start();
        return server;
    }

    /** Discovery whose pinned GET goes to the local server instead of the pinned public address. */
    private FakeDnsDiscovery localFetch(HttpServer server) {
        int port = server.getAddress().getPort();
        return new FakeDnsDiscovery(handler, "93.184.216.34") {
            @Override
            protected byte[] pinnedGet(String url, String host, String address) throws IOException {
                assertThat(address).isEqualTo("93.184.216.34");
                String local = url.replace("http://agents.example.com", "http://agents.example.com:" + port);
                return super.pinnedGet(local, host, "127.0.0.1");
            }
        };
    }

    @Test
    void fetchAgentCard_validCard_canonicalFingerprintMatchesPython() throws IOException {
        // Given: key order, floats and non-ASCII text exercise the canonical json.dumps form
        String card = "{\"name\":\"Weather \\u00e9 Agent\",\"version\":1.0,\"big\":1e16,\"small\":0.0001,\"n\":12,"
                + "\"protocolVersion\":\"1.0\",\"url\":\"https://agents.example.com/a2a\","
                + "\"z\":{\"b\":[1,2,{\"y\":null,\"x\":true}],\"a\":\"\\u2603\"}}";
        HttpServer server = serve(200, card.getBytes(StandardCharsets.UTF_8));
        FakeDnsDiscovery discovery = localFetch(server);

        // When
        DiscoveredCard fetched;
        try {
            fetched = discovery.fetchAgentCard("http://agents.example.com", null, true, false, true);
        } finally {
            server.stop(0);
        }

        // Then: digest computed with CPython json.dumps(sort_keys=True, separators=(",", ":"))
        assertThat(fetched.cardFingerprint())
                .isEqualTo("sha256:c3b32fa1cbc275add294608c70df2a01c59fa9b09c20d6e15454179cd81a992c");
        assertThat(fetched.sourceUrl()).isEqualTo("http://agents.example.com/");
        assertThat(fetched.cardPath()).isEqualTo("/.well-known/agent-card.json");
        assertThat(fetched.cardUrl()).isEqualTo("http://agents.example.com/.well-known/agent-card.json");
        assertThat(fetched.agentCard().keySet()).containsExactly("big", "n", "name", "protocolVersion", "small",
                "url", "version", "z");
        assertThat(fetched.selectedInterface()).containsEntry("url", "https://agents.example.com/a2a");
    }

    @Test
    void fetchAgentCard_non2xx_cardFetchFailed() throws IOException {
        // Given
        HttpServer server = serve(404, "{}".getBytes(StandardCharsets.UTF_8));
        FakeDnsDiscovery discovery = localFetch(server);

        // When / Then
        try {
            assertThatThrownBy(() -> discovery.fetchAgentCard("http://agents.example.com", null, true, false, true))
                    .isInstanceOfSatisfying(A2ADiscoveryError.class,
                            exc -> assertThat(exc.getCode()).isEqualTo("CARD_FETCH_FAILED"))
                    .hasMessage("Agent Card request failed");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchAgentCard_invalidJsonOrNoName_cardInvalid() throws IOException {
        // Given
        HttpServer notJson = serve(200, "not json".getBytes(StandardCharsets.UTF_8));
        HttpServer noName = serve(200, "{\"name\":\"  \"}".getBytes(StandardCharsets.UTF_8));

        // When / Then
        try {
            assertThatThrownBy(() -> localFetch(notJson).fetchAgentCard("http://agents.example.com", null, true,
                    false, true))
                    .isInstanceOf(A2ADiscoveryError.class).hasMessage("Agent Card is not valid JSON");
            assertThatThrownBy(() -> localFetch(noName).fetchAgentCard("http://agents.example.com", null, true,
                    false, true))
                    .isInstanceOf(A2ADiscoveryError.class).hasMessage("Agent Card must contain a name");
        } finally {
            notJson.stop(0);
            noName.stop(0);
        }
    }

    @Test
    void fetchAgentCard_bodyAboveLimit_cardInvalidTooLarge() throws IOException {
        // Given
        byte[] big = new byte[A2aDiscovery.MAX_CARD_BYTES + 1];
        java.util.Arrays.fill(big, (byte) ' ');
        HttpServer server = serve(200, big);

        // When / Then
        try {
            assertThatThrownBy(() -> localFetch(server).fetchAgentCard("http://agents.example.com", null, true,
                    false, true))
                    .isInstanceOf(A2ADiscoveryError.class).hasMessage("Agent Card is too large");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fetchAgentCard_interfaceOnPrivateNetwork_blockedBySecondValidation() throws IOException {
        // Given: the card is public but its JSON-RPC interface resolves to a private address
        String card = "{\"name\":\"A\",\"protocolVersion\":\"1.0\",\"url\":\"https://inner.example.com/a2a\"}";
        HttpServer server = serve(200, card.getBytes(StandardCharsets.UTF_8));
        FakeDnsDiscovery discovery = localFetch(server);
        discovery.map("inner.example.com", "10.0.0.5");

        // When / Then
        try {
            assertThatThrownBy(() -> discovery.fetchAgentCard("http://agents.example.com", null, true, false, true))
                    .isInstanceOfSatisfying(A2ADiscoveryError.class,
                            exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_BLOCKED"));
        } finally {
            server.stop(0);
        }
    }

    /** Discovery whose fetch returns a fixed card (Python fake_discovery fixture). */
    private A2aDiscovery stubFetch() {
        return new A2aDiscovery(handler, new A2ADiscoverySettingsService(handler),
                ServiceTemplateFixture.emptyProvider(Clock.class)) {
            @Override
            public DiscoveredCard fetchAgentCard(String url, String cardPath, boolean allowHttp,
                    boolean allowPrivateNetwork, boolean allowPublicHttp) {
                String path = cardPath == null ? A2aDiscovery.DEFAULT_CARD_PATH : cardPath;
                return new DiscoveredCard(url, path, url + path, "sha256:test",
                        map("name", "Weather Agent", "version", "1.0", "securityRequirements", List.of()),
                        Map.of("protocol_binding", "JSONRPC", "protocol_version", "1.0",
                                "url", "https://agents.example.com/a2a"));
            }
        };
    }

    @Test
    void createCandidate_thenGet_returnsStoredCardAndIsoExpiry() {
        // Given
        A2aDiscovery discovery = stubFetch();

        // When
        Map<String, Object> created = discovery.createCandidate("https://agents.example.com", null);
        DiscoveredCard stored = discovery.getCandidate((String) created.get("discovery_id"));

        // Then
        assertThat((String) created.get("discovery_id")).matches("disc_[0-9a-f]{32}");
        assertThat((String) created.get("expires_at")).endsWith("Z");
        assertThat(created).containsKeys("source_url", "card_path", "card_url", "card_fingerprint", "agent_card",
                "selected_interface");
        assertThat(stored.cardFingerprint()).isEqualTo("sha256:test");
        assertThat(stored.agentCard().get("name")).isEqualTo("Weather Agent");
        assertThat(stored.selectedInterface().get("url")).isEqualTo("https://agents.example.com/a2a");
    }

    @Test
    void getCandidate_expiredCandidate_notFoundAndDeleted() {
        // Given
        A2aDiscovery discovery = stubFetch();
        String id = (String) discovery.createCandidate("https://other.example.com", null).get("discovery_id");
        handler.update("a2a_outbound_discovery", Map.of("discovery_id", id),
                Map.of("expires_at", Utils.utcNow().minusSeconds(1)));

        // When / Then
        assertThatThrownBy(() -> discovery.getCandidate(id))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_NOT_FOUND"))
                .hasMessage("discovery candidate not found or expired");
        assertThat(handler.get("a2a_outbound_discovery", Map.of("discovery_id", id))).isEmpty();
        assertThatThrownBy(() -> discovery.getCandidate("disc_unknown"))
                .hasMessage("discovery candidate not found or expired");
    }

    @Test
    void createCandidate_hundredPending_limitReachedButExpiredArePurged() {
        // Given: 100 pending candidates
        A2aDiscovery discovery = stubFetch();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < A2aDiscovery.MAX_DISCOVERY_CANDIDATES; i++) {
            ids.add((String) discovery.createCandidate("https://agents.example.com", null).get("discovery_id"));
        }

        // When / Then: the 101st is refused
        assertThatThrownBy(() -> discovery.createCandidate("https://agents.example.com", null))
                .isInstanceOfSatisfying(A2ADiscoveryError.class,
                        exc -> assertThat(exc.getCode()).isEqualTo("DISCOVERY_LIMIT_REACHED"))
                .hasMessage("too many pending discoveries");

        // When one expires it is purged and a new candidate fits
        handler.update("a2a_outbound_discovery", Map.of("discovery_id", ids.get(0)),
                Map.of("expires_at", Utils.utcNow().minusSeconds(1)));
        Map<String, Object> created = discovery.createCandidate("https://agents.example.com", null);

        // Then
        assertThat(created.get("discovery_id")).isNotNull();
        assertThat(handler.countRecords("a2a_outbound_discovery", Map.of())).isEqualTo(100L);
    }
}
