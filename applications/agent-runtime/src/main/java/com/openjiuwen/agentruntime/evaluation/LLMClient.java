/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonWriteFeature;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.openjiuwen.agentruntime.AgentRuntimeConfig;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Port of agent_runtime/evaluation/llm.py (LLMClient).
 *
 * <p>OpenAI-compatible chat completions client (one short-lived connection per call). See {@link Llm} for
 * the module documentation (positioning, security and the recipe for adding a protocol).
 *
 * @since 2026-12-18
 */
public class LLMClient {

    private static final String DEFAULT_PROVIDER = "openai";

    private static final double DEFAULT_TIMEOUT = 60.0;

    private static final int DEFAULT_MAX_TOKENS = 16384;

    /** httpx {@code json=} body encoding: {@code json.dumps} default, i.e. ensure_ascii=True. */
    private static final ObjectWriter BODY_WRITER =
            Llm.JSON.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII);

    private final String baseUrl;

    private final String apiKey;

    private final String model;

    private final double timeout;

    private final HttpClient transport;

    private final boolean disableThinking;

    private final int maxTokens;

    private final String provider;

    /**
     * Disabled client (Python {@code LLMClient()}).
     */
    public LLMClient() {
        this(builder());
    }

    /**
     * Client with the Python defaults for everything but endpoint, key and model.
     *
     * @param baseUrl OpenAI-compatible base URL
     * @param apiKey API key (may be empty)
     * @param model model name
     */
    public LLMClient(String baseUrl, String apiKey, String model) {
        this(builder().baseUrl(baseUrl).apiKey(apiKey).model(model));
    }

    /**
     * Full constructor (Python keyword construction).
     *
     * @param builder settings
     */
    public LLMClient(Builder builder) {
        this.baseUrl = rstripSlash(builder.baseUrl == null ? "" : builder.baseUrl);
        this.apiKey = builder.apiKey == null ? "" : builder.apiKey;
        this.model = builder.model == null ? "" : builder.model;
        this.timeout = builder.timeout;
        this.transport = builder.transport;
        this.disableThinking = builder.disableThinking;
        this.maxTokens = builder.maxTokens;
        String rawProvider = builder.provider == null || builder.provider.isEmpty()
                ? DEFAULT_PROVIDER : builder.provider;
        this.provider = Llm.pyStrip(rawProvider).toLowerCase(Locale.ROOT);
    }

    /**
     * New builder with the Python defaults.
     *
     * @return builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builds the client from AgentRuntimeConfig (AGENT_RUNTIME_EVAL_LLM_* environment variables).
     *
     * @param arc service configuration
     * @return the client
     */
    public static LLMClient fromArc(AgentRuntimeConfig arc) {
        String providerValue = arc.evalLlmProvider();
        return new LLMClient(builder()
                .baseUrl(orEmpty(arc.evalLlmBaseUrl()))
                .apiKey(orEmpty(arc.evalLlmApiKey()))
                .model(orEmpty(arc.evalLlmModel()))
                .timeout(arc.evalLlmTimeout() == 0.0 ? DEFAULT_TIMEOUT : arc.evalLlmTimeout())
                .disableThinking(arc.evalLlmDisableThinking())
                .maxTokens(arc.evalLlmMaxTokens() == 0 ? DEFAULT_MAX_TOKENS : arc.evalLlmMaxTokens())
                .provider(providerValue == null || providerValue.isEmpty() ? DEFAULT_PROVIDER : providerValue));
    }

    /**
     * Enabled only when base_url and model are both non-empty (api_key is optional: intranet endpoints
     * without auth).
     *
     * @return whether the client is enabled
     */
    public boolean enabled() {
        return !baseUrl.isEmpty() && !model.isEmpty();
    }

    /**
     * Base URL without trailing slashes.
     *
     * @return base URL
     */
    public String baseUrl() {
        return baseUrl;
    }

    /**
     * Model name.
     *
     * @return model
     */
    public String model() {
        return model;
    }

    /**
     * Timeout in seconds.
     *
     * @return timeout
     */
    public double timeout() {
        return timeout;
    }

    /**
     * Whether thinking is disabled through {@code chat_template_kwargs}.
     *
     * @return flag
     */
    public boolean disableThinking() {
        return disableThinking;
    }

    /**
     * Completion token budget.
     *
     * @return max tokens
     */
    public int maxTokens() {
        return maxTokens;
    }

    /**
     * Normalised provider name (stripped, lower case).
     *
     * @return provider
     */
    public String provider() {
        return provider;
    }

    /**
     * Calls the LLM for analysis (any failure returns status=error, never throws).
     *
     * @param promptPayload evaluator payload {@code {service, scopes, findings}}
     * @return the call result
     */
    public LLMResult analyze(Map<String, Object> promptPayload) {
        if (!enabled()) {
            return LLMResult.error("llm disabled", 0.0);
        }
        if (!DEFAULT_PROVIDER.equals(provider)) {
            // Protocol whitelist: a new protocol = add a call<Provider> adapter below and register it
            // here (recipe in the Llm class docs). Unknown values fail with an actionable error and never
            // fall back silently: switching protocol changes endpoint, auth and response shape, so a
            // silent fallback would send the request to the wrong endpoint.
            // Message (Chinese, wire parity): "unknown AGENT_RUNTIME_EVAL_LLM_PROVIDER=<repr> (supported:
            // openai; for new protocol adapters see the evaluation/llm.py module comment)".
            return LLMResult.error(
                    "未知 AGENT_RUNTIME_EVAL_LLM_PROVIDER=" + Llm.pyRepr(provider)
                            + "(当前支持: openai;新协议适配见 evaluation/llm.py 模块注释)",
                    0.0);
        }
        String userText = Llm.dumps(Llm.buildPrompt(promptPayload));
        long t0 = System.nanoTime();
        try {
            OpenAiReply reply = callOpenai(clientFor(), userText);
            String text = reply.text();
            String reasoning = reply.reasoning();
            // Budget-exhaustion self-diagnosis (2026-09-04: a factory failure once surfaced as the
            // unreadable "llm output not parseable"; a configuration error should guide itself after one
            // failure): a reasoning model whose thinking eats the budget returns empty content but a
            // non-empty reasoning_content; truncation returns finish_reason=length (half a JSON, parsing
            // fails as well).
            if (Llm.pyStrip(text).isEmpty()) {
                if (!reasoning.isEmpty()) {
                    // Message (Chinese, wire parity): reasoning model exhausted the max_tokens budget
                    // (reasoning_content N chars, empty content): raise
                    // AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS (>=16384) or set
                    // AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING=true.
                    return LLMResult.error(
                            "reasoning 模型思考耗尽 max_tokens=" + maxTokens + " "
                                    + "预算(reasoning_content "
                                    + reasoning.codePointCount(0, reasoning.length()) + " 字符,"
                                    + "content 为空):请抬高 "
                                    + "AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS(≥16384)或开 "
                                    + "AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING=true",
                            elapsedMs(t0));
                }
                // Message (Chinese, wire parity): no reasoning_content either; check the endpoint
                // response or switch models.
                return LLMResult.error(
                        "llm returned empty content(无 reasoning_content;"
                                + "检查端点返回或换个模型)",
                        elapsedMs(t0));
            }
            if ("length".equals(reply.finish())) {
                // Message (Chinese, wire parity): output truncated by max_tokens (finish_reason=length,
                // JSON parsing must fail): raise AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS or set
                // AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING=true.
                return LLMResult.error(
                        "输出被 max_tokens=" + maxTokens + " 截断"
                                + "(finish_reason=length,JSON 解析必败):请抬高 "
                                + "AGENT_RUNTIME_EVAL_LLM_MAX_TOKENS 或开 "
                                + "AGENT_RUNTIME_EVAL_LLM_DISABLE_THINKING=true",
                        elapsedMs(t0));
            }
            return LLMResult.ok(text, elapsedMs(t0));
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return LLMResult.error(describe(exc), elapsedMs(t0));
        } catch (IOException | RuntimeException exc) {
            // Mirrors Python "except Exception": degradation path, must never break the evaluation.
            return LLMResult.error(describe(exc), elapsedMs(t0));
        }
    }

    /**
     * OpenAI-compatible chat completions adapter.
     *
     * <p>Returns the normalised triple {@code (text, reasoning, finish)}; finish uses OpenAI semantics
     * ("length" = truncated). A new protocol follows this shape as {@code call<Provider>} and is
     * registered in {@link #analyze(Map)}.
     */
    private OpenAiReply callOpenai(HttpClient client, String userText) throws IOException, InterruptedException {
        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", List.of(
                message("system", Llm.SYSTEM_PROMPT),
                message("user", userText)));
        requestBody.put("temperature", 0.2);
        requestBody.put("max_tokens", maxTokens);
        if (disableThinking) {
            // Reasoning models (GLM family, served by vLLM): reasoning counts against max_tokens; an
            // exhausted budget yields empty content and parsing fails (GLM-5.3 measured 17k-22k reasoning
            // characters). Whether vLLM honours chat_template_kwargs depends on the server template; when
            // off, the max_tokens budget is the fallback. Official OpenAI and other non-vLLM endpoints do
            // not know this key, hence opt-in.
            requestBody.put("chat_template_kwargs", Map.of("enable_thinking", false));
        }
        String url = baseUrl + "/chat/completions";
        URI uri = URI.create(url);
        HttpRequest.Builder request = HttpRequest.newBuilder(withoutUserInfo(uri))
                .timeout(timeoutDuration())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(BODY_WRITER.writeValueAsString(requestBody),
                        StandardCharsets.UTF_8));
        Optional<String> basic = basicAuth(uri);
        if (basic.isPresent()) {
            // httpx turns URL credentials into BasicAuth, whose auth flow overwrites any explicit
            // Authorization header (including the Bearer header below); the credentials never go on the wire
            // as part of the request target.
            request.header("Authorization", basic.get());
        } else if (!apiKey.isEmpty()) {
            request.header("Authorization", "Bearer " + apiKey);
        }
        HttpResponse<byte[]> resp = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        raiseForStatus(resp.statusCode(), url);
        Object data;
        try {
            data = Llm.JSON.readValue(resp.body(), Object.class);
        } catch (JsonProcessingException exc) {
            throw new PyError("JSONDecodeError", exc.getOriginalMessage(), exc);
        }
        Map<?, ?> dataMap = asDict(data);
        Object choices = dataMap.get("choices");
        Object choice = Llm.truthy(choices) ? first(choices) : Map.of();
        Map<?, ?> choiceMap = asDict(choice);
        Map<?, ?> messageMap = asDict(Llm.or(choiceMap.get("message"), Map.of()));
        return new OpenAiReply(
                Llm.pyStr(Llm.or(messageMap.get("content"), "")),
                Llm.pyStr(Llm.or(messageMap.get("reasoning_content"), "")),
                Llm.pyStr(Llm.or(choiceMap.get("finish_reason"), "")));
    }

    /** The request URI without the user info part (httpx never sends it in the request target). */
    private static URI withoutUserInfo(URI uri) {
        if (uri.getRawUserInfo() == null) {
            return uri;
        }
        String text = uri.toString();
        return URI.create(text.replaceFirst(Pattern.quote(uri.getRawUserInfo() + "@"), ""));
    }

    /** httpx {@code BasicAuth(url.username, url.password)} when the URL carries credentials. */
    private static Optional<String> basicAuth(URI uri) {
        String raw = uri.getRawUserInfo();
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        int colon = raw.indexOf(':');
        String user = unquote(colon >= 0 ? raw.substring(0, colon) : raw);
        String password = colon >= 0 ? unquote(raw.substring(colon + 1)) : "";
        if (user.isEmpty() && password.isEmpty()) {
            return Optional.empty();
        }
        String token = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return Optional.of("Basic " + token);
    }

    /** Python {@code urllib.parse.unquote}: percent-decoding only, a {@code +} stays a plus sign. */
    private static String unquote(String text) {
        return URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8);
    }

    private HttpClient clientFor() {
        if (transport != null) {
            return transport;
        }
        // One short-lived client per call, like "async with httpx.AsyncClient(...)" in Python.
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeoutDuration())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private Duration timeoutDuration() {
        return Duration.ofMillis(Math.max(1L, Math.round(timeout * 1000.0)));
    }

    private static Map<String, Object> message(String role, String content) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", role);
        msg.put("content", content);
        return msg;
    }

    private static Map<?, ?> asDict(Object value) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw new PyError("AttributeError", "object has no attribute 'get'", null);
    }

    private static Object first(Object value) {
        if (value instanceof List<?> list) {
            return list.get(0);
        }
        if (value instanceof String str) {
            return str.substring(0, str.offsetByCodePoints(0, 1));
        }
        throw new PyError("KeyError", "0", null);
    }

    /** httpx {@code Response.raise_for_status()} (non-2xx raises HTTPStatusError). */
    private static void raiseForStatus(int status, String url) {
        if (status >= 200 && status < 300) {
            return;
        }
        String errorType = switch (status / 100) {
            case 1 -> "Informational response";
            case 3 -> "Redirect response";
            case 4 -> "Client error";
            case 5 -> "Server error";
            default -> "Invalid status code";
        };
        String message = errorType + " '" + status + " " + reasonPhrase(status) + "' for url '" + url + "'\n"
                + "For more information check: https://developer.mozilla.org/en-US/docs/Web/HTTP/Status/" + status;
        throw new PyError("HTTPStatusError", message, null);
    }

    private static String reasonPhrase(int status) {
        return switch (status) {
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 307 -> "Temporary Redirect";
            case 308 -> "Permanent Redirect";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 408 -> "Request Timeout";
            case 409 -> "Conflict";
            case 413 -> "Request Entity Too Large";
            case 415 -> "Unsupported Media Type";
            case 422 -> "Unprocessable Entity";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 501 -> "Not Implemented";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "";
        };
    }

    /**
     * Python {@code f"{type(exc).__name__}: {exc}"[:300]} with httpx-like type names; user info of the
     * base URL is redacted so credentials embedded in the URL never reach the report.
     */
    private String describe(Exception exc) {
        String name;
        if (exc instanceof PyError py) {
            name = py.pyName;
        } else if (exc instanceof HttpConnectTimeoutException) {
            name = "ConnectTimeout";
        } else if (exc instanceof HttpTimeoutException) {
            name = "ReadTimeout";
        } else if (exc instanceof ConnectException) {
            name = "ConnectError";
        } else if (exc instanceof InterruptedException) {
            name = "CancelledError";
        } else {
            name = exc.getClass().getSimpleName();
        }
        String detail = exc instanceof PyError py ? py.detail : Objects.toString(exc.getMessage(), "");
        return Llm.slice(redact(name + ": " + detail), 300);
    }

    private String redact(String text) {
        Optional<String> userInfo = userInfo();
        return userInfo.map(info -> text.replace(info + "@", "[secure]@")).orElse(text);
    }

    private Optional<String> userInfo() {
        try {
            return Optional.ofNullable(URI.create(baseUrl).getRawUserInfo()).filter(s -> !s.isEmpty());
        } catch (IllegalArgumentException exc) {
            // A malformed base URL has no parseable user info; nothing to redact.
            return Optional.empty();
        }
    }

    private static double elapsedMs(long t0) {
        return (System.nanoTime() - t0) / 1_000_000.0;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String rstripSlash(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    /** Normalised adapter output {@code (text, reasoning, finish)}. */
    private record OpenAiReply(String text, String reasoning, String finish) {
    }

    /** Exception carrying the Python exception type name used in the error text. */
    private static final class PyError extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String pyName;

        private final String detail;

        PyError(String pyName, String detail, Throwable cause) {
            super(pyName + ": " + detail, cause);
            this.pyName = pyName;
            this.detail = detail;
        }
    }

    /**
     * Mutable builder with the Python constructor defaults.
     */
    public static final class Builder {

        private String baseUrl = "";

        private String apiKey = "";

        private String model = "";

        private double timeout = DEFAULT_TIMEOUT;

        private HttpClient transport;

        private boolean disableThinking;

        private int maxTokens = DEFAULT_MAX_TOKENS;

        private String provider = DEFAULT_PROVIDER;

        private Builder() {
        }

        /**
         * Sets the base URL.
         *
         * @param value base URL
         * @return this builder
         */
        public Builder baseUrl(String value) {
            this.baseUrl = value;
            return this;
        }

        /**
         * Sets the API key.
         *
         * @param value API key
         * @return this builder
         */
        public Builder apiKey(String value) {
            this.apiKey = value;
            return this;
        }

        /**
         * Sets the model.
         *
         * @param value model
         * @return this builder
         */
        public Builder model(String value) {
            this.model = value;
            return this;
        }

        /**
         * Sets the timeout in seconds.
         *
         * @param value timeout
         * @return this builder
         */
        public Builder timeout(double value) {
            this.timeout = value;
            return this;
        }

        /**
         * Injects the HTTP client (Python httpx transport injection point, used by tests).
         *
         * @param value client, or null for one short-lived client per call
         * @return this builder
         */
        public Builder transport(HttpClient value) {
            this.transport = value;
            return this;
        }

        /**
         * Sets the disable-thinking flag.
         *
         * @param value flag
         * @return this builder
         */
        public Builder disableThinking(boolean value) {
            this.disableThinking = value;
            return this;
        }

        /**
         * Sets the completion token budget.
         *
         * @param value max tokens
         * @return this builder
         */
        public Builder maxTokens(int value) {
            this.maxTokens = value;
            return this;
        }

        /**
         * Sets the provider.
         *
         * @param value provider
         * @return this builder
         */
        public Builder provider(String value) {
            this.provider = value;
            return this;
        }
    }
}
