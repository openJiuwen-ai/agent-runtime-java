/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Port of tests/unit_tests/manager/test_model_template_connectivity.py.
 *
 * <p>The Python tests patch {@code _resolve_addresses} and swap the httpx transport for a {@code MockTransport};
 * here a subclass overrides {@code resolveAddresses} and {@code sendPinned}. The oversized-response case runs the
 * real pinned HTTP/1.1 transport against a local server. The router case
 * ({@code test_router_test_connection_for_saved_template}) belongs to the router package and is not ported here.
 *
 * @since 2026-12-18
 */
class ModelTemplateConnectivityTest {
    private static final String PUBLIC_IP = "93.184.216.34";
    private static final String PRIVATE_IP = "10.1.2.3";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** One request as the fake transport saw it. */
    private record Seen(String method, ModelTemplateConnectivity.PinnedTarget target, Map<String, String> headers,
            Map<String, Object> body) {
        String path() {
            return target.parts().path();
        }
    }

    /** Fake upstream: decides the response from the request. */
    @FunctionalInterface
    private interface Upstream {
        ModelTemplateConnectivity.PinnedResponse respond(Seen request) throws IOException;
    }

    /** Probe with patched DNS and transport (Python monkeypatch of _resolve_addresses + MockTransport). */
    private static final class FakeProbe extends ModelTemplateConnectivity {
        private final String ip;
        private final Upstream upstream;
        private final List<Seen> seen = new ArrayList<>();

        FakeProbe(String ip, Upstream upstream) {
            this.ip = ip;
            this.upstream = upstream;
        }

        @Override
        protected List<String> resolveAddresses(String hostname, int port) {
            return List.of(ip);
        }

        @Override
        @SuppressWarnings("unchecked")
        protected PinnedResponse sendPinned(ProbeContext ctx, String method, PinnedTarget target,
                Map<String, String> headers, byte[] body) throws IOException {
            Map<String, Object> parsed = body == null ? null : JSON.readValue(body, Map.class);
            Seen request = new Seen(method, target, headers, parsed);
            seen.add(request);
            return upstream.respond(request);
        }
    }

    private static ModelTemplateConnectivity.PinnedResponse json(int status, Object body) throws IOException {
        return new ModelTemplateConnectivity.PinnedResponse(status, JSON.writeValueAsBytes(body));
    }

    private static Map<String, Object> okCompletion(String content) {
        return Map.of("choices", List.of(Map.of("message", Map.of("role", "assistant", "content", content))),
                "usage", Map.of("completion_tokens", 1));
    }

    @Test
    void normalizeModelApiBase_chatCompletionsSuffix_strippedAndProbeUrlsBuilt() {
        // Given / When / Then
        assertThat(ModelTemplateConnectivity.normalizeModelApiBase("https://api.example.com/v1/chat/completions"))
                .isEqualTo("https://api.example.com/v1");
        assertThat(ModelTemplateConnectivity.chatProbeUrl("https://api.example.com/v1/", "OpenAI"))
                .isEqualTo("https://api.example.com/v1/chat/completions");
        assertThat(ModelTemplateConnectivity.chatProbeUrl("https://api.anthropic.com/v1/", "Anthropic"))
                .isEqualTo("https://api.anthropic.com/v1/messages");
    }

    @Test
    void buildProbeHeaders_openaiAndAnthropic_authKeptAndHostBlocked() {
        // Given
        Map<String, Object> data = Map.of("headers", Map.of(
                "X-Custom", "1", "Authorization", "Bearer hijack", "Host", "evil.example"));

        // When
        Map<String, String> openai = ModelTemplateConnectivity.buildProbeHeaders("sk-test", "OpenAI", data);
        Map<String, String> anthropic = ModelTemplateConnectivity.buildProbeHeaders("sk-ant", "Anthropic", null);

        // Then
        assertThat(openai.get("Authorization")).isEqualTo("Bearer sk-test");
        assertThat(openai.get("X-Custom")).isEqualTo("1");
        assertThat(openai.get("Content-Type")).isEqualTo("application/json");
        assertThat(openai.keySet()).noneMatch(key -> key.equalsIgnoreCase("host"));
        assertThat(anthropic.get("x-api-key")).isEqualTo("sk-ant");
        assertThat(anthropic.get("anthropic-version")).isNotEmpty();
    }

    @Test
    void probe_successfulCompletion_okWithPinnedAddressAndOriginalHost() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).endsWith("/chat/completions");
            assertThat(request.headers().get("Authorization")).isEqualTo("Bearer sk-ok");
            // IP pin: the request goes to the resolved address, Host/SNI keep the original host.
            assertThat(request.target().address()).isEqualTo(PUBLIC_IP);
            assertThat(request.target().parts().netloc()).isEqualTo("api.example.com");
            assertThat(request.target().host()).isEqualTo("api.example.com");
            assertThat(request.body().get("model")).isEqualTo("gpt-test");
            assertThat(request.body().get("messages")).isEqualTo(List.of(Map.of("role", "user", "content", "Hi")));
            assertThat(request.body().get("max_tokens")).isIn(3, 16);
            return json(200, okCompletion("Hi"));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("status_code")).isEqualTo(200);
        assertThat(result.get("model_id_found")).isEqualTo(true);
        assertThat((String) result.get("detail")).contains("completion succeeded");
        assertThat(result.get("error_code")).isNull();
    }

    @Test
    void probe_reasoningModelRejectsMaxTokens_retriesWithMaxCompletionTokens() throws IOException {
        // Given
        List<String> seenFields = new ArrayList<>();
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if (request.body().containsKey("max_tokens")) {
                seenFields.add("max_tokens");
                return json(400, Map.of("error", Map.of(
                        "message", "Unsupported parameter: 'max_tokens' is not supported with this model. "
                                + "Use 'max_completion_tokens' instead.",
                        "type", "invalid_request_error", "param", "max_tokens", "code", "unsupported_parameter")));
            }
            assertThat(request.body()).containsKey("max_completion_tokens");
            seenFields.add("max_completion_tokens");
            assertThat(request.body().get("max_completion_tokens")).isIn(3, 16);
            return json(200, okCompletion("ok"));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "o1-mini", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(seenFields.subList(0, 2)).containsExactly("max_tokens", "max_completion_tokens");
    }

    @Test
    void probe_modelsReachableButEmptyCompletion_emptyResponseFailure() throws IOException {
        // Given: only /models answers with a catalog; the completion has no output (false positive fix)
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if (request.path().endsWith("/models")) {
                return json(200, Map.of("data", List.of(Map.of("id", "gpt-test"))));
            }
            return json(200, Map.of("choices", List.of(Map.of("message", Map.of("content", "")))));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "gpt-test", "OpenAI", null, false, null);

        // Then: both budgets (3 and 16) were tried
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("empty_response");
        assertThat(result.get("detail")).isEqualTo("empty response from model");
        assertThat(probe.seen).hasSize(2);
        assertThat(probe.seen.get(1).body().get("max_tokens")).isEqualTo(16);
    }

    @Test
    void probe_invalidApiKey401_authFailureWithDetail() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP,
                request -> json(401, Map.of("error", Map.of("message", "invalid api key"))));

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "bad",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("status_code")).isEqualTo(401);
        assertThat(result.get("error_code")).isEqualTo("auth");
        assertThat((String) result.get("detail")).contains("invalid api key");
        assertThat(result.get("model_id_found")).isNull();
    }

    @Test
    void classifyConnectionError_statusMarkersAndExceptions_stableCodes() {
        // Given / When / Then
        assertThat(ModelTemplateConnectivity.classifyConnectionError(402, "Payment Required")).isEqualTo("balance");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(429, "")).isEqualTo("rate_limit");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(404, "")).isEqualTo("not_found");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(404, "The model 'x' does not exist"))
                .isEqualTo("model_not_found");
        // Gateways often answer 401 for a wrong model_id; model hints in the body win.
        assertThat(ModelTemplateConnectivity.classifyConnectionError(401, "The model `test\u9519\u8bef` does not exist"))
                .isEqualTo("model_not_found");
        // A bare "does not exist" must not override key/project 401s.
        assertThat(ModelTemplateConnectivity.classifyConnectionError(401, "The API key does not exist"))
                .isEqualTo("auth");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(403, "The project does not exist"))
                .isEqualTo("auth");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(503, "")).isEqualTo("server");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(400, "bad request")).isEqualTo("http_error");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(400, "Invalid API key provided"))
                .isEqualTo("auth");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(null, null, new SocketTimeoutException("slow")))
                .isEqualTo("timeout");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(null, null, new ConnectException("refused")))
                .isEqualTo("network");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(null, null,
                new ModelTemplateConnectivity.InvalidUrlException("bad port"))).isEqualTo("network");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(null, null, new ProbeTargetBlocked("blocked")))
                .isEqualTo("target_blocked");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(301, "")).isEqualTo("redirect");
        assertThat(ModelTemplateConnectivity.classifyConnectionError(302, "")).isEqualTo("redirect");
    }

    @Test
    void probe_401AndModelAbsentFromCatalog_modelNotFound() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if ("GET".equals(request.method()) && request.path().endsWith("/models")) {
                return json(200, Map.of("data", List.of(Map.of("id", "real-model"))));
            }
            return json(401, Map.of("error", Map.of("message", "Unauthorized")));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "test\u9519\u8bef", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("model_not_found");
        assertThat(result.get("model_id_found")).isEqualTo(false);
        assertThat(result.get("detail")).isEqualTo("Unauthorized; model_id not listed in provider /models catalog");
        // The catalog GET drops Content-Type and keeps the pinned address.
        Seen catalog = probe.seen.get(1);
        assertThat(catalog.headers()).doesNotContainKey("Content-Type").containsKey("Authorization");
        assertThat(catalog.target().address()).isEqualTo(PUBLIC_IP);
    }

    @Test
    void probe_401WhenCatalogAlso401_staysAuth() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if ("GET".equals(request.method()) && request.path().endsWith("/models")) {
                return json(401, Map.of("error", Map.of("message", "invalid api key")));
            }
            return json(401, Map.of("error", Map.of("message", "Unauthorized")));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "bad",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("auth");
    }

    @Test
    void probe_401WhenUnauthenticatedCatalogListsModel_staysAuth() throws IOException {
        // Given (#7622): wrong key, /models is not authenticated and lists the model
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if ("GET".equals(request.method()) && request.path().endsWith("/models")) {
                return json(200, Map.of("data", List.of(Map.of("id", "gpt-test"))));
            }
            return json(401, Map.of("error", Map.of("message", "Unauthorized")));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "bad-key",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("auth");
    }

    @Test
    void probe_401WhenCatalog2xxWithoutIds_staysAuth() throws IOException {
        // Given: a bare 2xx on /models without a catalog must not refine to model_not_found
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            if ("GET".equals(request.method()) && request.path().endsWith("/models")) {
                return json(200, Map.of("ok", true));
            }
            return json(401, Map.of("error", Map.of("message", "Unauthorized")));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "bad-key",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("auth");
    }

    @Test
    void probe_invalidPort_structuredTargetBlockedFailure() {
        // Given: the port fails in urlsplit, no DNS or transport is needed
        ModelTemplateConnectivity probe = new ModelTemplateConnectivity();

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("http://example.com:abc/v1", "sk-ok",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("target_blocked");
        assertThat(result.get("detail")).isEqualTo("invalid probe URL");
        assertThat(result.get("status_code")).isNull();
    }

    @Test
    void probe_redirectResponse_redirectFailure() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP,
                request -> new ModelTemplateConnectivity.PinnedResponse(302, new byte[0]));

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("http://api.example.com/v1", "sk-ok",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("status_code")).isEqualTo(302);
        assertThat(result.get("error_code")).isEqualTo("redirect");
        assertThat(result.get("detail")).isEqualTo("HTTP 302");
    }

    @Test
    void probe_linkLocalMetadataAddress_targetBlocked() {
        // Given
        FakeProbe probe = new FakeProbe("169.254.169.254", request -> {
            throw new AssertionError("blocked targets must not be contacted");
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("http://169.254.169.254/latest/meta-data",
                "sk-ok", "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("target_blocked");
        assertThat(result.get("detail")).isEqualTo("target address is not allowed by network access policy");
    }

    @Test
    void probe_loopbackAddress_targetBlocked() {
        // Given
        FakeProbe probe = new FakeProbe("127.0.0.1", request -> {
            throw new AssertionError("blocked targets must not be contacted");
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("http://127.0.0.1:8080/v1", "sk-ok",
                "gpt-test", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("target_blocked");
    }

    @Test
    void probe_privateRfc1918Address_allowed() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PRIVATE_IP, request -> {
            assertThat(request.target().address()).isEqualTo(PRIVATE_IP);
            assertThat(request.method()).isEqualTo("POST");
            return json(200, okCompletion("ok"));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("http://llm.internal/v1", "sk-ok",
                "local-model", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("model_id_found")).isEqualTo(true);
    }

    @Test
    void probe_oversizedResponse_targetBlockedSizeLimit() throws IOException {
        // Given: a real upstream on localhost answering with one byte above the limit; the probe pins to it
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] big = new byte[ModelTemplateConnectivity.MAX_PROBE_RESPONSE_BYTES + 1];
        java.util.Arrays.fill(big, (byte) 'x');
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, big.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(big);
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        ModelTemplateConnectivity probe = new ModelTemplateConnectivity() {
            @Override
            protected List<String> resolveAddresses(String hostname, int targetPort) {
                return List.of(PUBLIC_IP);
            }

            @Override
            protected PinnedResponse sendPinned(ProbeContext ctx, String method, PinnedTarget target,
                    Map<String, String> headers, byte[] body) throws IOException {
                return super.sendPinned(ctx, method, new PinnedTarget(target.parts(), port, target.host(),
                        "127.0.0.1"), headers, body);
            }
        };

        // When
        Map<String, Object> result;
        try {
            result = probe.probeModelTemplateConnection("http://api.example.com/v1", "sk-ok", "gpt-test",
                    "OpenAI", null, false, null);
        } finally {
            server.stop(0);
        }

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("target_blocked");
        assertThat((String) result.get("detail")).contains("size limit");
    }

    @Test
    void probe_realTransport_sendsPinnedRequestWithOriginalHostHeader() throws IOException {
        // Given: a local upstream that records the Host header and request body
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> hosts = new ArrayList<>();
        List<String> bodies = new ArrayList<>();
        server.createContext("/", exchange -> {
            hosts.add(exchange.getRequestHeaders().getFirst("Host"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = JSON.writeValueAsBytes(okCompletion("Hi"));
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream stream = exchange.getResponseBody()) {
                stream.write(out);
            }
        });
        server.start();
        int port = server.getAddress().getPort();
        ModelTemplateConnectivity probe = new ModelTemplateConnectivity() {
            @Override
            protected List<String> resolveAddresses(String hostname, int targetPort) {
                return List.of(PUBLIC_IP);
            }

            @Override
            protected PinnedResponse sendPinned(ProbeContext ctx, String method, PinnedTarget target,
                    Map<String, String> headers, byte[] body) throws IOException {
                return super.sendPinned(ctx, method, new PinnedTarget(target.parts(), port, target.host(),
                        "127.0.0.1"), headers, body);
            }
        };

        // When
        Map<String, Object> result;
        try {
            result = probe.probeModelTemplateConnection("http://api.example.com/v1", "sk-ok", "gpt-test",
                    "OpenAI", null, false, null);
        } finally {
            server.stop(0);
        }

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(hosts).containsExactly("api.example.com");
        assertThat(bodies.get(0)).contains("\"model\":\"gpt-test\"").contains("\"max_tokens\":3");
    }

    @Test
    void probe_modelIdMissing404_modelNotFound() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP,
                request -> json(404, Map.of("error", Map.of("message", "The model '\u4e71' does not exist"))));

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "\u4e71", "OpenAI", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(false);
        assertThat(result.get("model_id_found")).isEqualTo(false);
        assertThat(result.get("error_code")).isEqualTo("model_not_found");
    }

    @Test
    void probe_anthropicProvider_messagesPathAndApiKeyHeader() throws IOException {
        // Given
        FakeProbe probe = new FakeProbe(PUBLIC_IP, request -> {
            assertThat(request.path()).endsWith("/messages");
            assertThat(request.headers().get("x-api-key")).isEqualTo("sk-ant");
            assertThat(request.body()).doesNotContainKey("stream");
            return json(200, Map.of("content", List.of(Map.of("type", "text", "text", "Hello")),
                    "usage", Map.of("output_tokens", 1)));
        });

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.anthropic.com/v1", "sk-ant",
                "claude-test", "Anthropic", null, false, null);

        // Then
        assertThat(result.get("ok")).isEqualTo(true);
        assertThat(result.get("model_id_found")).isEqualTo(true);
    }

    @Test
    void probe_timeoutAbove30Seconds_cappedAndTransportTimeoutClassified() {
        // Given: the transport times out
        List<Double> timeouts = new ArrayList<>();
        ModelTemplateConnectivity probe = new ModelTemplateConnectivity() {
            @Override
            protected List<String> resolveAddresses(String hostname, int port) {
                return List.of(PUBLIC_IP);
            }

            @Override
            protected PinnedResponse sendPinned(ProbeContext ctx, String method, PinnedTarget target,
                    Map<String, String> headers, byte[] body) throws IOException {
                timeouts.add(ctx.timeoutSec());
                throw new SocketTimeoutException("Read timed out");
            }
        };

        // When
        Map<String, Object> result = probe.probeModelTemplateConnection("https://api.example.com/v1", "sk-ok",
                "gpt-test", "OpenAI", 99, false, null);

        // Then
        assertThat(timeouts).containsExactly(30.0);
        assertThat(result.get("error_code")).isEqualTo("timeout");
        assertThat(result.get("detail")).isEqualTo("request timed out: Read timed out");
    }
}
