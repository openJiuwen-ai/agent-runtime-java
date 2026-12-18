/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.AgentRuntimeConfig;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Port of the client part of tests/evaluation/test_llm.py (enablement / transport tri-state / budget
 * self-diagnosis). The httpx {@code MockTransport} is replaced by a loopback {@link HttpServer}.
 *
 * @since 2026-12-18
 */
class LLMClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    /** One recorded request. */
    private record Seen(String path, Map<String, List<String>> headers, Map<String, Object> body) {
    }

    /** Canned response. */
    private record Reply(int status, String body) {
    }

    private HttpServer server;
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private volatile Reply reply = new Reply(200, "{}");

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        Map<String, Object> body = raw.length == 0 ? Map.of()
            : JSON.readValue(raw, new TypeReference<Map<String, Object>>() {
            });
        seen.add(new Seen(exchange.getRequestURI().getPath(), new HashMap<>(exchange.getRequestHeaders()), body));
        byte[] out = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), out.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(out);
        }
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    private void replyWithChoice(Map<String, Object> choice) throws IOException {
        reply = new Reply(200, JSON.writeValueAsString(Map.of("choices", List.of(choice))));
    }

    private static Map<String, Object> payload() {
        return Map.of("service", Map.of());
    }

    @Test
    void fromArc_withoutEnv_isDisabled() {
        // Given no AGENT_RUNTIME_EVAL_LLM_BASE_URL / MODEL
        LLMClient client = LLMClient.fromArc(AgentRuntimeConfig.fromEnv(name -> null));
        // When / Then
        assertThat(client.enabled()).isFalse();
        assertThat(client.timeout()).isEqualTo(60.0);
        assertThat(client.maxTokens()).isEqualTo(16384);
        assertThat(client.provider()).isEqualTo("openai");
    }

    @Test
    void enabled_requiresBaseUrlAndModel() {
        // Given / When / Then
        assertThat(new LLMClient("http://x/v1", "", "m").enabled()).isTrue();
        assertThat(new LLMClient("http://x/v1", "", "").enabled()).isFalse();
        assertThat(new LLMClient("", "", "m").enabled()).isFalse();
    }

    @Test
    void analyze_unknownProvider_selfDiagnoses() {
        // Given: protocol whitelist, unknown provider -> actionable error naming the env var, never a fallback
        LLMClient client = new LLMClient(LLMClient.builder().baseUrl("http://llm.test/v1").model("m")
            .provider("anthropic"));
        // When
        LLMResult result = client.analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).contains("AGENT_RUNTIME_EVAL_LLM_PROVIDER").contains("'anthropic'");
    }

    @Test
    void provider_default_isOpenaiAndNormalisesCase() {
        // Given / When / Then
        assertThat(new LLMClient("http://x", "", "m").provider()).isEqualTo("openai");
        assertThat(new LLMClient(LLMClient.builder().baseUrl("http://x").model("m").provider(" OpenAI "))
            .provider()).isEqualTo("openai");
        assertThat(new LLMClient("http://x//", "", "m").baseUrl()).isEqualTo("http://x");
    }

    @Test
    void analyze_ok_postsChatCompletions() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", "{\"summary\": \"ok\"}")));
        LLMClient client = new LLMClient(base(), "k", "m");
        // When
        LLMResult result = client.analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("ok");
        assertThat(result.text()).isEqualTo("{\"summary\": \"ok\"}");
        Seen request = seen.get(0);
        assertThat(request.path()).isEqualTo("/v1/chat/completions");
        assertThat(request.headers().get("Authorization")).containsExactly("Bearer k");
        assertThat(request.body()).containsEntry("model", "m").containsEntry("temperature", 0.2)
            .containsEntry("max_tokens", 16384).doesNotContainKey("chat_template_kwargs");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) request.body().get("messages");
        assertThat(messages).extracting(m -> m.get("role")).containsExactly("system", "user");
        assertThat(messages.get(0).get("content")).isEqualTo(Llm.SYSTEM_PROMPT);
        assertThat(messages.get(1).get("content")).isEqualTo("{\"service\":{},\"scopes\":[],\"findings\":[]}");
    }

    @Test
    void analyze_noApiKey_sendsNoAuthorization() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", "{}")));
        // When
        new LLMClient(base(), "", "m").analyze(payload());
        // Then
        assertThat(seen.get(0).headers()).doesNotContainKey("Authorization");
    }

    @Test
    void analyze_urlCredentials_useBasicAuthLikeHttpx() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", "{}")));
        String url = base().replace("http://", "http://us%40er:p+ss@");
        // When
        LLMResult result = new LLMClient(url, "k", "m").analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("ok");
        String expected = "Basic " + Base64.getEncoder()
            .encodeToString("us@er:p+ss".getBytes(StandardCharsets.UTF_8));
        assertThat(seen.get(0).headers().get("Authorization")).containsExactly(expected);
    }

    @Test
    void analyze_httpError_degrades() {
        // Given
        reply = new Reply(500, "boom");
        LLMClient client = new LLMClient(base(), "", "m");
        // When
        LLMResult result = client.analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).startsWith("HTTPStatusError: Server error '500 Internal Server Error' for url '"
            + base() + "/chat/completions'");
    }

    @Test
    void analyze_httpErrorWithUrlCredentials_redactsThem() {
        // Given
        reply = new Reply(500, "boom");
        String url = base().replace("http://", "http://user:pass@");
        // When
        LLMResult result = new LLMClient(url, "", "m").analyze(payload());
        // Then
        assertThat(result.error()).contains("500").doesNotContain("user:pass");
    }

    @Test
    void analyze_disabled_shortCircuits() {
        // Given an unconfigured client / When
        LLMResult result = new LLMClient().analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).isEqualTo("llm disabled");
        assertThat(seen).isEmpty();
    }

    @Test
    void analyze_disableThinkingSwitch_addsChatTemplateKwargs() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", "{\"summary\": \"ok\"}")));
        LLMClient on = new LLMClient(LLMClient.builder().baseUrl(base()).model("m").disableThinking(true));
        LLMClient off = new LLMClient(base(), "", "m");
        // When / Then
        assertThat(on.analyze(payload()).status()).isEqualTo("ok");
        assertThat(seen.get(seen.size() - 1).body().get("chat_template_kwargs"))
            .isEqualTo(Map.of("enable_thinking", false));
        assertThat(off.analyze(payload()).status()).isEqualTo("ok");
        assertThat(seen.get(seen.size() - 1).body()).doesNotContainKey("chat_template_kwargs");
    }

    @Test
    void analyze_maxTokens_sentInBody() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", "{\"summary\": \"ok\"}")));
        LLMClient client = new LLMClient(LLMClient.builder().baseUrl(base()).model("m").maxTokens(16384));
        // When / Then
        assertThat(client.analyze(payload()).status()).isEqualTo("ok");
        assertThat(seen.get(0).body().get("max_tokens")).isEqualTo(16384);
    }

    @Test
    void analyze_reasoningBudgetExhausted_selfDiagnoses() throws IOException {
        // Given: the reasoning model's thinking ate the whole budget
        replyWithChoice(Map.of(
            "message", Map.of("content", "", "reasoning_content", "思".repeat(18000)),
            "finish_reason", "length"));
        LLMClient client = new LLMClient(LLMClient.builder().baseUrl(base()).model("m").maxTokens(1024));
        // When
        LLMResult result = client.analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).contains("AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS")
            .contains("AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING").contains("18000").contains("max_tokens=1024");
    }

    @Test
    void analyze_lengthTruncation_selfDiagnoses() throws IOException {
        // Given: finish_reason=length with half a JSON
        replyWithChoice(Map.of("message", Map.of("content", "{\"summary\": \"半截"), "finish_reason", "length"));
        // When
        LLMResult result = new LLMClient(base(), "", "m").analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).contains("截断").contains("MAX_TOKENS");
    }

    @Test
    void analyze_emptyContentWithoutReasoning_pointsAtEndpoint() throws IOException {
        // Given
        replyWithChoice(Map.of("message", Map.of("content", ""), "finish_reason", "stop"));
        // When
        LLMResult result = new LLMClient(base(), "", "m").analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).contains("empty content").doesNotContain("MAX_TOKENS");
    }

    @Test
    void analyze_noChoices_treatedAsEmptyContent() {
        // Given: (data.get("choices") or [{}])[0]
        reply = new Reply(200, "{\"choices\": []}");
        // When
        LLMResult result = new LLMClient(base(), "", "m").analyze(payload());
        // Then
        assertThat(result.error()).startsWith("llm returned empty content");
    }

    @Test
    void analyze_nonJsonBody_reportsJsonDecodeError() {
        // Given
        reply = new Reply(200, "<html>");
        // When
        LLMResult result = new LLMClient(base(), "", "m").analyze(payload());
        // Then
        assertThat(result.status()).isEqualTo("error");
        assertThat(result.error()).startsWith("JSONDecodeError: ");
    }

    @Test
    void fromArc_disableThinkingEnv_isPlumbed() {
        // Given
        Map<String, String> env = new HashMap<>(Map.of(
            "AGENT_RUNTIME_EVAL_LLM_BASE_URL", "http://x/v1",
            "AGENT_RUNTIME_EVAL_LLM_MODEL", "m",
            "AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING", "true"));
        // When / Then
        assertThat(LLMClient.fromArc(AgentRuntimeConfig.fromEnv(env::get)).disableThinking()).isTrue();
        env.put("AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING", "0");
        assertThat(LLMClient.fromArc(AgentRuntimeConfig.fromEnv(env::get)).disableThinking()).isFalse();
        assertThat(LLMClient.fromArc(AgentRuntimeConfig.fromEnv(env::get)).enabled()).isTrue();
    }

    @Test
    void fromArc_zeroTimeoutAndTokens_fallBackToDefaults() {
        // Given: Python "or 60.0" / "or 16384"
        AgentRuntimeConfig arc = AgentRuntimeConfig.builder().evalLlmTimeout(0.0).evalLlmMaxTokens(0)
            .evalLlmProvider("").build();
        // When
        LLMClient client = LLMClient.fromArc(arc);
        // Then
        assertThat(client.timeout()).isEqualTo(60.0);
        assertThat(client.maxTokens()).isEqualTo(16384);
        assertThat(client.provider()).isEqualTo("openai");
        assertThat(new ArrayList<>(seen)).isEmpty();
    }
}
