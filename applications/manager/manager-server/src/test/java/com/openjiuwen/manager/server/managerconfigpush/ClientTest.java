/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.managerconfigpush;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.core.template.A2ADiscoverySettingsService;
import com.openjiuwen.manager.server.core.template.A2aDiscovery;
import com.openjiuwen.manager.server.infrastructure.Db;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * Ports of tests/unit_tests/manager/test_runtime_push_reject_detail.py, the {@code gateway_request} cases of
 * tests/unit_tests/manager/test_a2a_gateway_transport.py that need no real network, and the push cases of
 * tests/unit_tests/manager/test_local_offline_mode.py.
 *
 * <p>The Python tests replace {@code httpx.AsyncClient} with fakes; here a loopback HTTP server stands in for the
 * Gateway / Runtime. The link mTLS mode is off (no {@code LINK_MTLS_MODE} in the test environment).
 *
 * @since 2026-12-18
 */
class ClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;

    private final AtomicInteger status = new AtomicInteger(200);

    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");

    private final List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();

    private Endpoint endpoint;

    private DevMode devMode;

    private Client client;

    private String base;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            Map<String, Object> seen = new LinkedHashMap<>();
            seen.put("method", exchange.getRequestMethod());
            seen.put("path", exchange.getRequestURI().getPath());
            seen.put("content_type", exchange.getRequestHeaders().getFirst("Content-Type"));
            seen.put("host", exchange.getRequestHeaders().getFirst("Host"));
            seen.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            requests.add(seen);
            byte[] body = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();

        endpoint = mock(Endpoint.class);
        devMode = mock(DevMode.class);
        A2aDiscovery discovery = new A2aDiscovery(mock(DbHandler.class), mock(A2ADiscoverySettingsService.class),
                new StaticListableBeanFactory().getBeanProvider(java.time.Clock.class));
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("a2aDiscovery", discovery);
        client = new Client(new Settings(key -> null), devMode, mock(Db.class), endpoint,
                beans.getBeanProvider(A2aDiscovery.class));
    }

    @AfterEach
    void tearDown() {
        client.close();
        server.stop(0);
    }

    private static Client.Response response(int statusCode, Object json) throws IOException {
        return new Client.Response(statusCode, JSON.writeValueAsString(json));
    }

    private Map<String, Object> sentBody(int index) throws IOException {
        @SuppressWarnings("unchecked")
        Map<String, Object> body = JSON.readValue((String) requests.get(index).get("body"), Map.class);
        return body;
    }

    // ------------------------------------------------------------------ _reject_detail

    @Test
    void rejectDetail_runtimeEnvelope_prefersErrorMessage() throws IOException {
        // Given
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("ok", false);
        envelope.put("error_code", "VALIDATION");
        envelope.put("error_message", "template 't1' volumes not mounted by any container: ['data1']");

        // When / Then
        assertThat(Client.rejectDetail(response(400, envelope)))
                .isEqualTo("template 't1' volumes not mounted by any container: ['data1']");
    }

    @Test
    void rejectDetail_fastApiDetail_usedAsFallback() throws IOException {
        // Given / When / Then
        assertThat(Client.rejectDetail(response(400, Map.of("detail", "gateway said no"))))
                .isEqualTo("gateway said no");
        assertThat(Client.rejectDetail(response(400, Map.of("detail", Map.of("msg", " nested ")))))
                .isEqualTo("nested");
    }

    @Test
    void rejectDetail_pydantic422List_extractsLocAndMsg() throws IOException {
        // Given
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "int_parsing");
        item.put("loc", List.of("body", "priority"));
        item.put("msg", "Input should be a valid integer, unable to parse string as an integer");
        item.put("input", "10000000000000000000");

        // When / Then
        assertThat(Client.rejectDetail(response(422, Map.of("detail", List.of(item)))))
                .isEqualTo("body.priority: Input should be a valid integer, unable to parse string as an integer");
    }

    @Test
    void rejectDetail_multiple422Items_joinedWithSemicolons() throws IOException {
        // Given
        List<Object> detail = new ArrayList<>();
        detail.add(Map.of("type", "int_parsing", "loc", List.of("body", "priority"),
                "msg", "Input should be a valid integer"));
        detail.add(Map.of("type", "missing", "loc", List.of("body", "policy_name"), "msg", "Field required"));
        detail.add(Map.of("type", "value_error", "msg", "Value error, bad percent"));
        detail.add(Map.of("type", "no_msg", "loc", List.of("body", "x")));
        detail.add("plain string detail item");

        // When / Then
        assertThat(Client.rejectDetail(response(422, Map.of("detail", detail)))).isEqualTo(
                "body.priority: Input should be a valid integer; body.policy_name: Field required; "
                        + "Value error, bad percent; plain string detail item");
    }

    @Test
    void rejectDetail_listWithoutReadableItems_fallsBackToText() throws IOException {
        // Given
        List<Object> detail = List.of(Map.of("type", "x", "loc", List.of("body")), Map.of("type", "y"));

        // When / Then
        assertThat(Client.rejectDetail(response(422, Map.of("detail", detail)))).startsWith("{");
    }

    @Test
    void rejectDetail_nonJsonOrTrailingData_returnsTruncatedText() {
        // Given
        String longText = "x".repeat(600);

        // When / Then: Python json.loads rejects trailing data, so the raw text is returned
        assertThat(Client.rejectDetail(new Client.Response(500, longText))).hasSize(500);
        assertThat(Client.rejectDetail(new Client.Response(400, "{\"detail\": \"a\"} trailing")))
                .isEqualTo("{\"detail\": \"a\"} trailing");
        assertThat(Client.rejectDetail(new Client.Response(400, "[1, 2]"))).isEqualTo("[1, 2]");
    }

    // ------------------------------------------------------------------ http_request

    @Test
    void httpRequest_runtime4xx_raisesCleanMessage() {
        // Given
        status.set(400);
        responseBody.set("{\"ok\": false, \"error_code\": \"VALIDATION\", \"error_message\":"
                + " \"containers[0].env[1].name 'QA_V_RUN' duplicates an earlier env entry\"}");

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "runtime", "POST", "/api/session/config_sync",
                Map.of(), base))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("containers[0].env[1].name 'QA_V_RUN' duplicates an earlier env entry");
    }

    @Test
    void httpRequest_gateway4xx_passesThroughDetail() {
        // Given
        status.set(400);
        responseBody.set("{\"detail\": \"bad gateway payload\"}");

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "gateway", "PUT", "/api/v1/logging", Map.of(),
                base + "/"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("bad gateway payload");
        assertThat(requests.get(0).get("method")).isEqualTo("PUT");
        assertThat(requests.get(0).get("path")).isEqualTo("/api/v1/logging");
    }

    @Test
    void httpRequest_gateway422ListDetail_passesThroughReadable() {
        // Given
        status.set(422);
        responseBody.set("{\"detail\": [{\"type\": \"int_parsing\", \"loc\": [\"body\", \"priority\"],"
                + " \"msg\": \"Input should be a valid integer\", \"input\": \"10000000000000000000\"}]}");

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "gateway", "PUT", "/api/v1/workspace-quota/policies",
                Map.of(), base))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("body.priority: Input should be a valid integer");
    }

    @Test
    void httpRequest_5xx_keepsStatusWrapper() {
        // Given
        status.set(503);
        responseBody.set("{\"detail\": \"down\"}");

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "gateway", "POST", "/api/v1/x", null, base))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("gateway HTTP push rejected status=503 detail='down'");
    }

    @Test
    void httpRequest_4xxWithEmptyBody_keepsStatusWrapper() {
        // Given
        status.set(404);
        responseBody.set("");

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "runtime", "POST", "/api/x", null, base))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("runtime HTTP push rejected status=404 detail=''");
    }

    @Test
    void httpRequest_success_sendsJsonBodyAndReturnsResponse() throws IOException {
        // Given
        responseBody.set("{\"data\": {\"result\": 1}}");

        // When
        Client.Response resp = client.httpRequest("jid-1", "gateway", "patch", "/api/v1/x", null, base);

        // Then: a null body is sent as {} with method upper-cased
        assertThat(resp.statusCode()).isEqualTo(200);
        assertThat(requests.get(0).get("method")).isEqualTo("PATCH");
        assertThat(requests.get(0).get("content_type")).isEqualTo("application/json");
        assertThat(sentBody(0)).isEmpty();
    }

    @Test
    void httpRequest_invalidArguments_raiseValueErrors() {
        // Given / When / Then
        assertThatThrownBy(() -> client.httpRequest(" ", "gateway", "GET", "/x", null, base))
                .hasMessage("cluster_id is required");
        assertThatThrownBy(() -> client.httpRequest("jid", "gateway", "GET", "x", null, base))
                .hasMessage("path must start with /: 'x'");
        assertThatThrownBy(() -> client.httpRequest("jid", "runtime", "GET", "/x", null, " / "))
                .hasMessage("runtime endpoint is required");
    }

    @Test
    void httpRequest_connectionRefused_wrapsTransportError() throws IOException {
        // Given: a port with no listener
        int port;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        String url = "http://127.0.0.1:" + port;

        // When / Then
        assertThatThrownBy(() -> client.httpRequest("jid-1", "gateway", "POST", "/api/v1/x", null, url))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("gateway HTTP push failed cluster_id='jid-1' url=" + url + "/api/v1/x: ")
                .hasCauseInstanceOf(IOException.class);
    }

    // ------------------------------------------------------------------ gateway_request / runtime_request

    @Test
    void gatewayRequest_ok_extractsResult() {
        // Given
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn(base);
        responseBody.set("{\"data\": {\"result\": {\"id\": 7}}}");

        // When
        Map<String, Object> result = client.gatewayRequest(" gateway-1 ", "POST", "/api/v1/logging",
                Map.of("level", "INFO"));

        // Then
        assertThat(result).containsEntry("success_flag", true).containsEntry("transport", "http")
                .containsEntry("result", Map.of("id", 7));
    }

    @Test
    void gatewayRequest_dataWithoutResultOrNonJson_usesDataOrNull() {
        // Given
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn(base);
        responseBody.set("{\"data\": {\"items\": []}}");

        // When
        Map<String, Object> inner = client.gatewayRequest("gateway-1", "POST", "/api/v1/x", null);
        responseBody.set("not json");
        Map<String, Object> none = client.gatewayRequest("gateway-1", "POST", "/api/v1/x", null);

        // Then
        assertThat(inner.get("result")).isEqualTo(Map.of("items", List.of()));
        assertThat(none).containsEntry("result", null);
    }

    @Test
    void gatewayRequest_credentialReplaceOverHttp_blockedByNetworkPolicy() {
        // Given
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn("http://10.0.0.8:8188");
        Map<String, Object> payload = Map.of("credential", Map.of("operation", "replace", "value", "secret"));

        // When / Then
        assertThatThrownBy(() -> client.gatewayRequest("gateway-1", "POST", "/api/v1/a2a-outbound-templates",
                payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("network access settings");
        assertThat(requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "100.64.0.1", "8.8.8.8"})
    void gatewayRequest_credentialReplaceToDisallowedAddress_blocked(String host) {
        // Given: http allowed and private networks allowed, but public http is not
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn("http://" + host + ":8188");
        Map<String, Object> policy = Map.of("allow_http", true, "allow_private_network", true,
                "allow_public_http", false);
        Map<String, Object> payload = Map.of("credential", Map.of("operation", "replace", "value", "secret"),
                "data", Map.of("network_policy", policy));

        // When / Then
        assertThatThrownBy(() -> client.gatewayRequest("gateway-1", "PATCH", "/api/v1/a2a-outbound-templates",
                payload))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("A2A credential sync blocked by network access settings: ");
        assertThat(requests).isEmpty();
    }

    static Stream<Arguments> networkPolicyMatrix() {
        List<Arguments> out = new ArrayList<>();
        boolean[][] flagSets = {
            {false, false, false}, {true, true, false}, {true, false, true}, {false, true, true}, {true, true, true},
        };
        for (String host : List.of("10.0.0.8", "8.8.8.8", "127.0.0.1", "169.254.169.254", "100.64.0.1")) {
            for (String scheme : List.of("http", "https")) {
                for (boolean[] flags : flagSets) {
                    for (String method : List.of("POST", "PATCH")) {
                        out.add(Arguments.of(host, scheme, flags[0], flags[1], flags[2], method));
                    }
                }
            }
        }
        return out.stream();
    }

    /**
     * Port of {@code test_credential_sync_network_policy}. The Python test sends the allowed combinations to a
     * mock transport; here no request may reach a real 10.0.0.8 / 8.8.8.8, so allowed combinations are checked at
     * the policy step (the pinned address is the literal host) and blocked ones through {@code gatewayRequest}.
     */
    @ParameterizedTest
    @MethodSource("networkPolicyMatrix")
    void gatewayRequest_credentialReplaceNetworkPolicyMatrix_matchesPython(String host, String scheme,
            boolean allowHttp, boolean allowPrivateNetwork, boolean allowPublicHttp, String method) {
        // Given
        boolean allowed = ("8.8.8.8".equals(host) || ("10.0.0.8".equals(host) && allowPrivateNetwork))
                && ("https".equals(scheme) || (allowHttp && (!"8.8.8.8".equals(host) || allowPublicHttp)));
        String gatewayEndpoint = scheme + "://" + host + ":8188";
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn(gatewayEndpoint);
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("allow_http", allowHttp);
        policy.put("allow_private_network", allowPrivateNetwork);
        policy.put("allow_public_http", allowPublicHttp);
        Map<String, Object> payload = Map.of("credential", Map.of("operation", "replace", "value", "secret"),
                "data", Map.of("network_policy", policy));
        A2aDiscovery discovery = new A2aDiscovery(mock(DbHandler.class), mock(A2ADiscoverySettingsService.class),
                new StaticListableBeanFactory().getBeanProvider(java.time.Clock.class));

        // When / Then
        if (allowed) {
            Map.Entry<String, String> target = discovery.validateTarget(gatewayEndpoint, allowHttp,
                    allowPrivateNetwork, allowPublicHttp);
            assertThat(target).isEqualTo(Map.entry(host, host));
        } else {
            assertThatThrownBy(() -> client.gatewayRequest("gateway-1", method, "/api/v1/a2a-outbound-templates",
                    payload))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("network access settings");
            assertThat(requests).isEmpty();
        }
    }

    /**
     * Port of {@code test_credential_sync_pins_validated_dns_address}: the request goes to the address the network
     * check validated while the Host header keeps the original name. The Python test fakes {@code getaddrinfo}; here
     * the validated target is faked and the loopback server stands in for the pinned address (plain http, since the
     * pinned TLS path uses the JVM default trust store).
     */
    @Test
    void gatewayRequest_credentialReplace_pinsValidatedAddressAndKeepsHost() throws IOException {
        // Given
        int port = server.getAddress().getPort();
        String gatewayEndpoint = "http://gateway.internal:" + port;
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn(gatewayEndpoint);
        responseBody.set("{\"data\": {\"result\": \"ok\"}}");
        List<List<Object>> validated = new CopyOnWriteArrayList<>();
        A2aDiscovery pinning = new A2aDiscovery(mock(DbHandler.class), mock(A2ADiscoverySettingsService.class),
                new StaticListableBeanFactory().getBeanProvider(java.time.Clock.class)) {
            @Override
            public Map.Entry<String, String> validateTarget(String url, boolean allowHttp,
                    boolean allowPrivateNetwork, boolean allowPublicHttp) {
                validated.add(List.of(url, allowHttp, allowPrivateNetwork, allowPublicHttp));
                return Map.entry("gateway.internal", "127.0.0.1");
            }
        };
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("a2aDiscovery", pinning);
        Client pinnedClient = new Client(new Settings(key -> null), devMode, mock(Db.class), endpoint,
                beans.getBeanProvider(A2aDiscovery.class));
        Map<String, Object> payload = Map.of("credential", Map.of("operation", "replace", "value", "secret"),
                "data", Map.of("network_policy", Map.of("allow_private_network", true, "allow_http", true)));

        // When
        Map<String, Object> result;
        try {
            result = pinnedClient.gatewayRequest("gateway-1", "POST", "/api/v1/a2a-outbound-templates", payload);
        } finally {
            pinnedClient.close();
        }

        // Then
        assertThat(validated).containsExactly(List.of(gatewayEndpoint, true, true, false));
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0)).containsEntry("method", "POST")
                .containsEntry("path", "/api/v1/a2a-outbound-templates")
                .containsEntry("host", "gateway.internal:" + port);
        assertThat(sentBody(0).get("credential")).isEqualTo(Map.of("operation", "replace", "value", "secret"));
        assertThat(result).containsEntry("result", "ok").containsEntry("transport", "http");
    }

    @Test
    void gatewayRequest_credentialClearOrKeep_doesNotRequireHttps() throws IOException {
        // Given
        when(endpoint.requireGatewayEndpoint("gateway-1")).thenReturn(base);
        responseBody.set("{\"data\": {\"result\": \"ok\"}}");

        // When
        client.gatewayRequest("gateway-1", "POST", "/api/v1/a2a-outbound-templates",
                Map.of("credential", Map.of("operation", "clear")));
        client.gatewayRequest("gateway-1", "PATCH", "/api/v1/a2a-outbound-templates/agent-1",
                Map.of("template_name", "renamed", "credential", Map.of("operation", "keep")));

        // Then
        assertThat(sentBody(0).get("credential")).isEqualTo(Map.of("operation", "clear"));
        assertThat(sentBody(1).get("credential")).isEqualTo(Map.of("operation", "keep"));
    }

    @Test
    void containsCredentialReplace_nestedStructures_detected() {
        // Given / When / Then
        assertThat(Client.containsCredentialReplace(Map.of("a", List.of(Map.of("operation", "replace",
                "value", "")))))
                .isTrue();
        assertThat(Client.containsCredentialReplace(Map.of("operation", "replace"))).isFalse();
        assertThat(Client.containsCredentialReplace(List.of("replace"))).isFalse();
    }

    @Test
    void runtimeRequest_okFalse_raisesErrorMessage() {
        // Given
        when(endpoint.requireRuntimeEndpoint("jid-1")).thenReturn(base);
        responseBody.set("{\"ok\": false, \"error_message\": \"bad config\"}");

        // When / Then
        assertThatThrownBy(() -> client.runtimeRequest("jid-1", "POST", "/api/session/config_sync", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("bad config");
        responseBody.set("{\"ok\": false, \"error_message\": \"\"}");
        assertThatThrownBy(() -> client.runtimeRequest("jid-1", "POST", "/api/session/config_sync", Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("agent runtime request failed");
    }

    @Test
    void runtimeRequest_okBodyOrNonObject_returnsBodyOrOk() {
        // Given
        when(endpoint.requireRuntimeEndpoint("jid-1")).thenReturn(base);
        responseBody.set("{\"ok\": true, \"applied\": 2}");

        // When
        Map<String, Object> body = client.runtimeRequest("jid-1", "POST", "/api/session/config_sync", null);
        responseBody.set("[]");
        Map<String, Object> fallback = client.runtimeRequest("jid-1", "POST", "/api/session/config_sync", null);

        // Then
        assertThat(body).containsEntry("ok", true).containsEntry("applied", 2);
        assertThat(fallback).isEqualTo(Map.of("ok", true));
    }

    @Test
    void gatewayAndRuntimeRequest_offlineMode_resolveEndpointWithoutHttp() {
        // Given
        when(devMode.offlineDevEnabled()).thenReturn(true);
        when(endpoint.requireGatewayEndpoint("cluster-1")).thenReturn("http://gateway.default:19000");
        when(endpoint.requireRuntimeEndpoint("cluster-1")).thenReturn("http://runtime.default:19000");

        // When
        Map<String, Object> gateway = client.gatewayRequest("cluster-1", "POST", "/api/config",
                Map.of("example", true));
        Map<String, Object> runtime = client.runtimeRequest("cluster-1", "POST", "/api/config",
                Map.of("example", true));

        // Then
        verify(endpoint).requireGatewayEndpoint("cluster-1");
        verify(endpoint).requireRuntimeEndpoint("cluster-1");
        assertThat(requests).isEmpty();
        assertThat(gateway).containsEntry("simulated", true).containsEntry("transport", "local-offline")
                .containsEntry("success_flag", true);
        assertThat(gateway.get("result")).isEqualTo(Map.of("items", List.of(), "simulated", true));
        assertThat(runtime).isEqualTo(Map.of("ok", true, "simulated", true, "transport", "local-offline"));
    }

    @Test
    void gatewayAndRuntimeRequest_offlineUnknownInstance_stillRejected() {
        // Given
        when(devMode.offlineDevEnabled()).thenReturn(true);
        when(endpoint.requireGatewayEndpoint("missing")).thenThrow(new IllegalArgumentException("instance not found"));
        when(endpoint.requireRuntimeEndpoint("missing")).thenThrow(new IllegalArgumentException("instance not found"));

        // When / Then
        assertThatThrownBy(() -> client.gatewayRequest("missing", "POST", "/api/config", Map.of()))
                .hasMessageContaining("instance not found");
        assertThatThrownBy(() -> client.runtimeRequest("missing", "POST", "/api/config", Map.of()))
                .hasMessageContaining("instance not found");
        assertThat(requests).isEmpty();
    }
}
