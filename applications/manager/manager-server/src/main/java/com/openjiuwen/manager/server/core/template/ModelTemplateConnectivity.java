/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.template;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/template/model_template_connectivity.py.
 *
 * <p>Probes model template connectivity the way the user plane does: a minimal chat completion, not merely
 * {@code GET /models}. The probe resolves the target host once, admits it through the network access policy (public
 * global addresses, or purely RFC 1918 private addresses), then sends the request to the pinned IP while keeping the
 * original host name for the {@code Host} header and TLS SNI (DNS rebinding protection).
 *
 * <p>Python uses {@code httpx}; this port uses a small HTTP/1.1 client over a pinned socket because neither Spring
 * {@code RestClient} nor {@code java.net.http.HttpClient} allow connecting to one IP while presenting another host
 * name for SNI and {@code Host}.
 *
 * @since 2026-12-18
 */
@Component
public class ModelTemplateConnectivity {
    /** Largest probe response body read into memory (same order as a2a_discovery.MAX_CARD_BYTES). */
    public static final int MAX_PROBE_RESPONSE_BYTES = 1_048_576;

    private static final Logger LOG = LoggerFactory.getLogger(ModelTemplateConnectivity.class);

    private static final double DEFAULT_TIMEOUT_SEC = 15.0;
    private static final double MAX_TIMEOUT_SEC = 30.0;
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    /** Same as the user-plane probe_model_connection: retry once with a larger budget after a small one fails. */
    private static final int[] PROBE_TOKEN_LIMITS = {3, 16};

    private static final String MAX_TOKENS = "max_tokens";
    private static final String MAX_COMPLETION_TOKENS = "max_completion_tokens";
    private static final String EMPTY_RESPONSE_DETAIL = "empty response from model";
    private static final int DETAIL_LIMIT = 300;

    /** Same as a2a_discovery: allow enterprise intranet models but reject loopback / link-local / metadata etc. */
    private static final List<Cidr> PRIVATE_NETWORKS = cidrs("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16");

    /** Python {@code ipaddress} IPv4 {@code _private_networks} (used by {@code is_global}). */
    private static final List<Cidr> IPV4_NON_GLOBAL = cidrs(
            "0.0.0.0/8", "10.0.0.0/8", "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24",
            "192.0.0.170/31", "192.0.2.0/24", "192.168.0.0/16", "198.18.0.0/15", "198.51.100.0/24",
            "203.0.113.0/24", "240.0.0.0/4", "255.255.255.255/32");

    /** Python {@code ipaddress} IPv4 {@code _private_networks_exceptions}. */
    private static final List<Cidr> IPV4_GLOBAL_EXCEPTIONS = cidrs("192.0.0.9/32", "192.0.0.10/32");

    /** Python {@code ipaddress} IPv4 shared address space, never global. */
    private static final List<Cidr> IPV4_SHARED = cidrs("100.64.0.0/10");

    /** Python {@code ipaddress} IPv6 {@code _private_networks}. */
    private static final List<Cidr> IPV6_NON_GLOBAL = cidrs(
            "::1/128", "::/128", "::ffff:0:0/96", "64:ff9b:1::/48", "100::/64", "2001::/23", "2001:db8::/32",
            "2002::/16", "3fff::/20", "fc00::/7", "fe80::/10");

    /** Python {@code ipaddress} IPv6 {@code _private_networks_exceptions}. */
    private static final List<Cidr> IPV6_GLOBAL_EXCEPTIONS = cidrs(
            "2001:1::1/128", "2001:1::2/128", "2001:3::/32", "2001:4:112::/48", "2001:20::/28", "2001:30::/28");

    private static final Set<String> BLOCKED_REQUEST_HEADERS = Set.of(
            "authorization",
            "x-api-key",
            "anthropic-version",
            "host",
            "content-length",
            "transfer-encoding",
            "connection");

    /** Same keyword family as the user-plane model_error_messages, to fold upstream text into stable codes. */
    private static final List<String> BALANCE_MARKERS = List.of(
            "insufficient balance",
            "insufficient_balance",
            "insufficient quota",
            "insufficient_quota",
            "payment required",
            "\u4f59\u989d\u4e0d\u8db3",
            "\u6b20\u8d39");

    /** Wording that clearly points at the key itself; only this evidence makes auth win outright. */
    private static final List<String> EXPLICIT_AUTH_MARKERS = List.of(
            "invalid api key",
            "invalid_api_key",
            "incorrect api key",
            "api key \u65e0\u6548",
            "\u5bc6\u94a5\u65e0\u6548",
            "\u8ba4\u8bc1\u5931\u8d25",
            "\u9274\u6743\u5931\u8d25");

    private static final List<String> AUTH_MARKERS = concat(EXPLICIT_AUTH_MARKERS, List.of(
            "unauthorized",
            "authentication",
            "access denied"));

    private static final List<String> RATE_MARKERS = List.of(
            "rate limit",
            "rate_limit",
            "too many requests",
            "quota exceeded",
            "\u8bf7\u6c42\u8fc7\u4e8e\u9891\u7e41");

    /**
     * Must carry the "model" subject, so that "The API key does not exist" is not misread as a missing model.
     */
    private static final List<String> MODEL_NOT_FOUND_MARKERS = List.of(
            "model_not_found",
            "model not found",
            "model does not exist",
            "invalid model",
            "unknown model",
            "model is not available",
            "no such model",
            "not a valid model",
            "\u6a21\u578b\u4e0d\u5b58\u5728",
            "\u6a21\u578b\u540d\u79f0\u9519\u8bef",
            "\u6a21\u578b\u540d\u9519\u8bef",
            "\u6a21\u578b\u4e0d\u652f\u6301",
            "\u65e0\u6b64\u6a21\u578b",
            "\u65e0\u6743\u4f7f\u7528\u8be5\u6a21\u578b");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Creates the probe component.
     */
    public ModelTemplateConnectivity() {
        // Stateless: every probe opens its own pinned connection.
    }

    // ------------------------------------------------------------------ pure helpers

    /**
     * Strips the trailing slash; if a full chat path was entered, strips it back to the base address.
     *
     * @param apiBase configured API base
     * @return normalised base
     */
    public static String normalizeModelApiBase(String apiBase) {
        String base = rstrip(strip(apiBase == null ? "" : apiBase), '/');
        if (base.endsWith("/chat/completions")) {
            base = rstrip(base.substring(0, base.length() - "/chat/completions".length()), '/');
        }
        if (base.endsWith("/messages")) {
            base = rstrip(base.substring(0, base.length() - "/messages".length()), '/');
        }
        return base;
    }

    /**
     * OpenAI compatible providers use {@code /chat/completions}; Anthropic uses {@code /messages}.
     *
     * @param apiBase configured API base
     * @param modelProvider model provider name
     * @return probe URL
     */
    public static String chatProbeUrl(String apiBase, String modelProvider) {
        String base = normalizeModelApiBase(apiBase);
        if (isAnthropic(modelProvider)) {
            return base + "/messages";
        }
        return base + "/chat/completions";
    }

    private static boolean isAnthropic(String provider) {
        return "anthropic".equals(strip(provider == null ? "" : provider).toLowerCase(Locale.ROOT));
    }

    /**
     * Builds the probe request headers.
     *
     * @param apiKey API key (may be empty)
     * @param modelProvider model provider name
     * @param data template data blob; its {@code headers} object adds custom headers
     * @return ordered header map
     */
    public static Map<String, String> buildProbeHeaders(String apiKey, String modelProvider,
            Map<String, Object> data) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        headers.put("Content-Type", "application/json");
        String key = strip(apiKey == null ? "" : apiKey);
        if (isAnthropic(modelProvider)) {
            if (!key.isEmpty()) {
                headers.put("x-api-key", key);
            }
            headers.put("anthropic-version", ANTHROPIC_VERSION);
        } else if (!key.isEmpty()) {
            headers.put("Authorization", "Bearer " + key);
        }

        Object custom = data == null ? null : data.get("headers");
        if (custom instanceof Map<?, ?> customMap) {
            for (Map.Entry<?, ?> entry : customMap.entrySet()) {
                String name = strip(pyStr(entry.getKey()));
                if (name.isEmpty() || !(entry.getValue() instanceof String value)) {
                    continue;
                }
                // Never override the probe auth headers, nor Host and friends that would bypass the IP pin.
                if (BLOCKED_REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                headers.put(name, value);
            }
        }
        return headers;
    }

    /**
     * Builds the minimal completion request body ({@code Hi} plus a small output budget), using
     * {@code max_tokens}.
     *
     * @param modelId model id
     * @param modelProvider model provider name
     * @param maxTokens output token budget
     * @return request body
     */
    public static Map<String, Object> buildProbeBody(String modelId, String modelProvider, int maxTokens) {
        return buildProbeBody(modelId, modelProvider, maxTokens, MAX_TOKENS);
    }

    /**
     * Builds the minimal completion request body ({@code Hi} plus a small output budget).
     *
     * <p>OpenAI compatible requests use {@code max_tokens} by default; reasoning models such as o1/o3/gpt-5 reject
     * that field, so the probe loop retries with {@code max_completion_tokens}.
     *
     * @param modelId model id
     * @param modelProvider model provider name
     * @param maxTokens output token budget
     * @param tokenField {@code max_tokens} or {@code max_completion_tokens}
     * @return request body
     */
    public static Map<String, Object> buildProbeBody(String modelId, String modelProvider, int maxTokens,
            String tokenField) {
        String model = strip(modelId == null ? "" : modelId);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "Hi");
        Map<String, Object> body = new LinkedHashMap<>();
        if (isAnthropic(modelProvider)) {
            body.put("model", model);
            body.put(MAX_TOKENS, maxTokens);
            body.put("messages", List.of(message));
            return body;
        }
        String field = MAX_TOKENS.equals(tokenField) || MAX_COMPLETION_TOKENS.equals(tokenField)
                ? tokenField : MAX_TOKENS;
        body.put("model", model);
        body.put(field, maxTokens);
        body.put("stream", Boolean.FALSE);
        body.put("messages", List.of(message));
        return body;
    }

    /** Recognises "use max_completion_tokens instead" style 400s for the parameter compatibility retry. */
    private static boolean isUnsupportedMaxTokensParam(int statusCode, String detail) {
        if (statusCode != 400) {
            return false;
        }
        String text = (detail == null ? "" : detail).toLowerCase(Locale.ROOT);
        if (text.contains(MAX_COMPLETION_TOKENS) && text.contains(MAX_TOKENS)) {
            return true;
        }
        if (text.contains("unsupported_parameter") && text.contains(MAX_TOKENS)) {
            return true;
        }
        return text.contains("unsupported parameter") && text.contains(MAX_TOKENS);
    }

    /** Whether the completion proves the model really produced output (text or completion tokens). */
    static boolean completionHasOutput(Object payload) {
        if (!(payload instanceof Map<?, ?> map)) {
            return false;
        }
        // OpenAI compatible
        if (map.get("choices") instanceof List<?> choices) {
            for (Object choice : choices) {
                if (choice instanceof Map<?, ?> choiceMap && choiceHasOutput(choiceMap)) {
                    return true;
                }
            }
        }
        // Anthropic Messages
        Object contentBlocks = map.get("content");
        if (contentBlocks instanceof List<?> blocks) {
            for (Object block : blocks) {
                if (block instanceof Map<?, ?> blockMap) {
                    if (isNonBlankString(blockMap.get("text"))) {
                        return true;
                    }
                } else if (isNonBlankString(block)) {
                    return true;
                }
            }
        }
        if (isNonBlankString(contentBlocks)) {
            return true;
        }
        if (map.get("usage") instanceof Map<?, ?> usage) {
            for (String key : List.of("completion_tokens", "output_tokens")) {
                Object tokens = usage.get(key);
                // Python bool is an int subclass, so True counts as 1.
                if (tokens instanceof Boolean flag && flag) {
                    return true;
                }
                if (tokens instanceof Number number && number.doubleValue() > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean choiceHasOutput(Map<?, ?> choice) {
        if (choice.get("message") instanceof Map<?, ?> message) {
            if (isNonBlankString(message.get("content"))) {
                return true;
            }
            Object reasoning = message.get("reasoning_content");
            if (!pyTruthy(reasoning)) {
                reasoning = message.get("reasoning");
            }
            if (isNonBlankString(reasoning)) {
                return true;
            }
        }
        return isNonBlankString(choice.get("text"));
    }

    private static String errorDetailFromBytes(int statusCode, byte[] raw) {
        String decoded = new String(raw, StandardCharsets.UTF_8);
        String text = truncate(decoded, DETAIL_LIMIT);
        String fallback = text.isEmpty() ? "HTTP " + statusCode : text;
        Optional<Object> parsed = parseJson(decoded);
        if (parsed.isEmpty()) {
            return fallback;
        }
        if (parsed.get() instanceof Map<?, ?> body) {
            if (body.get("error") instanceof Map<?, ?> err) {
                List<String> parts = new ArrayList<>();
                for (String key : List.of("message", "code", "type", "param")) {
                    if (pyTruthy(err.get(key))) {
                        parts.add(strip(pyStr(err.get(key))));
                    }
                }
                if (!parts.isEmpty()) {
                    return truncate(String.join(" | ", parts), DETAIL_LIMIT);
                }
            }
            for (String key : List.of("detail", "message", "code")) {
                if (pyTruthy(body.get(key))) {
                    return truncate(pyStr(body.get(key)), DETAIL_LIMIT);
                }
            }
        }
        return fallback;
    }

    private static boolean hasExplicitAuthMarker(String detail) {
        String text = (detail == null ? "" : detail).toLowerCase(Locale.ROOT);
        return EXPLICIT_AUTH_MARKERS.stream().anyMatch(text::contains);
    }

    /** Missing-model check: a fixed phrase, or "model" and "does not exist" in the same text. */
    private static boolean looksLikeModelNotFound(String detail) {
        String text = (detail == null ? "" : detail).toLowerCase(Locale.ROOT);
        if (text.isEmpty()) {
            return false;
        }
        if (MODEL_NOT_FOUND_MARKERS.stream().anyMatch(text::contains)) {
            return true;
        }
        // Covers "The model 'x' does not exist" (model and "does not exist" separated by the id).
        return text.contains("model") && text.contains("does not exist");
    }

    /**
     * Folds a probe failure into a stable {@code error_code} that the frontend renders per language.
     *
     * @param statusCode HTTP status, or null
     * @param detail upstream detail text, or null
     * @param exc failure exception, or null
     * @return error code
     */
    public static String classifyConnectionError(Integer statusCode, String detail, Throwable exc) {
        if (exc instanceof ProbeTargetBlocked) {
            return "target_blocked";
        }
        if (exc instanceof SocketTimeoutException || exc instanceof HttpTimeoutException) {
            return "timeout";
        }
        // Python: httpx.InvalidURL (not an HTTPError) and httpx.HTTPError are both "network".
        if (exc instanceof IOException) {
            return "network";
        }

        String text = (detail == null ? "" : detail).toLowerCase(Locale.ROOT);
        Integer code = statusCode;

        if (BALANCE_MARKERS.stream().anyMatch(text::contains) || isCode(code, 402)) {
            return "balance";
        }
        // Model keywords win over 401/403: many gateways answer Unauthorized for a wrong model_id.
        // A bare "does not exist" is not used, so "API key does not exist" is not misread.
        if (looksLikeModelNotFound(text)) {
            return "model_not_found";
        }
        if (AUTH_MARKERS.stream().anyMatch(text::contains) || isCode(code, 401) || isCode(code, 403)) {
            return "auth";
        }
        if (RATE_MARKERS.stream().anyMatch(text::contains) || isCode(code, 429)) {
            return "rate_limit";
        }
        if (isCode(code, 404)) {
            return "not_found";
        }
        if (code != null && code >= 300 && code < 400) {
            return "redirect";
        }
        if (code != null && code >= 500) {
            return "server";
        }
        if (code != null && code >= 400) {
            return "http_error";
        }
        return "unknown";
    }

    /**
     * Classifies by status code and detail only.
     *
     * @param statusCode HTTP status, or null
     * @param detail upstream detail text, or null
     * @return error code
     */
    public static String classifyConnectionError(Integer statusCode, String detail) {
        return classifyConnectionError(statusCode, detail, null);
    }

    private static boolean isCode(Integer code, int expected) {
        return code != null && code == expected;
    }

    private static Map<String, Object> failure(int latencyMs, String checkedUrl, Integer statusCode, String detail,
            String errorCode, Boolean modelIdFound) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", Boolean.FALSE);
        out.put("latency_ms", latencyMs);
        out.put("status_code", statusCode);
        out.put("checked_url", checkedUrl);
        out.put("model_id_found", modelIdFound);
        out.put("detail", detail);
        out.put("error_code", errorCode);
        return out;
    }

    /**
     * Parses an OpenAI compatible {@code /models} catalog; empty when no non-empty id list can be obtained.
     *
     * <p>A bare 2xx is not enough: many gateways answer 200 on {@code /models} without authentication, so it cannot
     * prove the key is valid.
     */
    static Optional<Set<String>> parseModelsCatalogIds(byte[] raw) {
        Optional<Object> parsed = parseJson(new String(raw, StandardCharsets.UTF_8));
        if (parsed.isEmpty() || !(parsed.get() instanceof Map<?, ?> payload)) {
            return Optional.empty();
        }
        if (!(payload.get("data") instanceof List<?> rows) || rows.isEmpty()) {
            return Optional.empty();
        }
        Set<String> ids = new HashSet<>();
        for (Object row : rows) {
            if (row instanceof Map<?, ?> rowMap) {
                String itemId = strip(pyStrOrEmpty(rowMap.get("id")));
                if (!itemId.isEmpty()) {
                    ids.add(itemId);
                }
            } else if (row instanceof String text && !strip(text).isEmpty()) {
                ids.add(strip(text));
            }
        }
        return ids.isEmpty() ? Optional.empty() : Optional.of(ids);
    }

    // ------------------------------------------------------------------ network admission

    /**
     * Resolves a host name (overridable in tests so they do not depend on real DNS).
     *
     * @param hostname host name
     * @param port target port
     * @return sorted distinct addresses without IPv6 zone ids
     * @throws ProbeTargetBlocked when the host cannot be resolved
     */
    protected List<String> resolveAddresses(String hostname, int port) {
        InetAddress[] rows;
        try {
            rows = InetAddress.getAllByName(hostname);
        } catch (UnknownHostException exc) {
            throw new ProbeTargetBlocked("probe host cannot be resolved", exc);
        }
        Set<String> out = new TreeSet<>();
        for (InetAddress row : rows) {
            // getaddrinfo text form: dotted IPv4 or RFC 5952 compressed IPv6, without the zone id.
            out.add(A2aDiscovery.formatAddress(row));
        }
        return new ArrayList<>(out);
    }

    /**
     * Resolves and admits the target host; mirrors a2a_discovery._validate_target (RFC 1918 private allowed).
     *
     * <p>Allowed: public global addresses, or purely RFC 1918 private addresses (self-hosted enterprise models).
     * Rejected: loopback, link-local (including cloud metadata 169.254.169.254), multicast and other non-global
     * addresses.
     */
    private PinnedTarget validateProbeTarget(String url) {
        SplitUrl parts;
        int port;
        try {
            parts = SplitUrl.parse(url);
            Integer explicit = parts.port();
            port = explicit != null ? explicit : ("https".equals(parts.scheme()) ? 443 : 80);
        } catch (IllegalArgumentException exc) {
            throw new ProbeTargetBlocked("invalid probe URL", exc);
        }
        boolean schemeOk = "http".equals(parts.scheme()) || "https".equals(parts.scheme());
        if (!schemeOk || parts.hostname().isEmpty()) {
            throw new ProbeTargetBlocked("invalid probe URL");
        }
        List<String> addresses = resolveAddresses(parts.hostname(), port);
        if (addresses.isEmpty()) {
            throw new ProbeTargetBlocked("probe host cannot be resolved");
        }
        List<byte[]> resolved = new ArrayList<>();
        for (String address : addresses) {
            resolved.add(literalBytes(address));
        }
        boolean publicOnly = resolved.stream().allMatch(ModelTemplateConnectivity::isGlobal);
        boolean privateOnly = resolved.stream()
                .allMatch(address -> PRIVATE_NETWORKS.stream().anyMatch(network -> network.contains(address)));
        if (!(publicOnly || privateOnly)) {
            throw new ProbeTargetBlocked("target address is not allowed by network access policy");
        }
        String host = rstrip(parts.hostname().toLowerCase(Locale.ROOT), '.');
        return new PinnedTarget(parts, port, host, addresses.get(0));
    }

    private static byte[] literalBytes(String address) {
        try {
            // Address literals never trigger a DNS lookup.
            return InetAddress.getByName(address).getAddress();
        } catch (UnknownHostException exc) {
            throw new ProbeTargetBlocked("probe host cannot be resolved", exc);
        }
    }

    /** Python {@code ipaddress.ip_address(x).is_global}. */
    static boolean isGlobal(byte[] address) {
        if (address.length == 4) {
            if (IPV4_SHARED.stream().anyMatch(network -> network.contains(address))) {
                return false;
            }
            return !isPrivate(address, IPV4_NON_GLOBAL, IPV4_GLOBAL_EXCEPTIONS);
        }
        return !isPrivate(address, IPV6_NON_GLOBAL, IPV6_GLOBAL_EXCEPTIONS);
    }

    private static boolean isPrivate(byte[] address, List<Cidr> networks, List<Cidr> exceptions) {
        return networks.stream().anyMatch(network -> network.contains(address))
                && exceptions.stream().noneMatch(network -> network.contains(address));
    }

    // ------------------------------------------------------------------ probe

    /**
     * Sends a minimal {@code Hi} chat completion to check reachability, authentication and model availability.
     *
     * <p>Mirrors the user-plane {@code probe_model_connection}: success is decided by the completion, never by a bare
     * {@code GET /models}. On an ambiguous 401/403 the failure is corrected to {@code model_not_found} only when
     * {@code /models} yields a non-empty catalog that lacks the model id. Returns a structured result and never
     * throws for business failures; network and protocol errors also become {@code ok=false}. Failures carry an
     * {@code error_code} that the frontend maps to the page language.
     *
     * @param apiBase API base URL
     * @param apiKey API key
     * @param modelId model id
     * @param modelProvider model provider
     * @param timeout timeout in seconds, null or non-positive for the default (15 s); capped at 30 s
     * @param verifySsl whether TLS certificates are verified
     * @param data template data blob (custom {@code headers})
     * @return result dictionary ({@code ok, latency_ms, status_code, checked_url, model_id_found, detail,
     *     error_code})
     */
    public Map<String, Object> probeModelTemplateConnection(String apiBase, String apiKey, String modelId,
            String modelProvider, Number timeout, boolean verifySsl, Map<String, Object> data) {
        String checkedUrl = chatProbeUrl(apiBase, modelProvider);
        double rawTimeout = timeout != null ? timeout.doubleValue() : DEFAULT_TIMEOUT_SEC;
        if (rawTimeout <= 0) {
            rawTimeout = DEFAULT_TIMEOUT_SEC;
        }
        double timeoutSec = Math.min(rawTimeout, MAX_TIMEOUT_SEC);
        Map<String, String> headers = buildProbeHeaders(apiKey, modelProvider, data);
        ProbeContext ctx = new ProbeContext(timeoutSec, verifySsl, System.nanoTime());

        Map<String, Object> lastEmpty = null;
        try {
            PinnedTarget target = validateProbeTarget(checkedUrl);
            // OpenAI compatible: max_tokens first; after a reasoning model rejects it with 400, retry with
            // max_completion_tokens.
            List<String> tokenFields = isAnthropic(modelProvider)
                    ? List.of(MAX_TOKENS) : List.of(MAX_TOKENS, MAX_COMPLETION_TOKENS);
            for (int attempt = 0; attempt < PROBE_TOKEN_LIMITS.length; attempt++) {
                int maxTokens = PROBE_TOKEN_LIMITS[attempt];
                for (int fieldIdx = 0; fieldIdx < tokenFields.size(); fieldIdx++) {
                    String tokenField = tokenFields.get(fieldIdx);
                    Map<String, Object> body = buildProbeBody(modelId, modelProvider, maxTokens, tokenField);
                    PinnedResponse resp = sendPinned(ctx, "POST", target, headers, toJsonBytes(body));
                    int latencyMs = ctx.latencyMs();
                    // Redirects are not followed; any non-2xx (including 3xx portals / forced https) fails.
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        String detail = errorDetailFromBytes(resp.statusCode(), resp.body());
                        if (MAX_TOKENS.equals(tokenField) && fieldIdx + 1 < tokenFields.size()
                                && isUnsupportedMaxTokensParam(resp.statusCode(), detail)) {
                            // o1/o3/gpt-5 etc.: retry the same budget with max_completion_tokens.
                            continue;
                        }
                        String errorCode = classifyConnectionError(resp.statusCode(), detail, null);
                        AuthRefinement refined = refineAuthFailure(ctx, target, headers,
                                new ProbeFailure(apiBase, modelId, resp.statusCode(), detail, errorCode));
                        Boolean modelIdFound = refined.modelIdFound();
                        if (modelIdFound == null && "model_not_found".equals(refined.errorCode())) {
                            modelIdFound = Boolean.FALSE;
                        }
                        return failure(latencyMs, checkedUrl, resp.statusCode(), refined.detail(),
                                refined.errorCode(), modelIdFound);
                    }

                    Object payload = parseJson(new String(resp.body(), StandardCharsets.UTF_8)).orElse(null);
                    if (completionHasOutput(payload)) {
                        Map<String, Object> ok = new LinkedHashMap<>();
                        ok.put("ok", Boolean.TRUE);
                        ok.put("latency_ms", latencyMs);
                        ok.put("status_code", resp.statusCode());
                        ok.put("checked_url", checkedUrl);
                        ok.put("model_id_found", Boolean.TRUE);
                        ok.put("detail", "reachable; model completion succeeded");
                        ok.put("error_code", null);
                        return ok;
                    }

                    lastEmpty = failure(latencyMs, checkedUrl, resp.statusCode(), EMPTY_RESPONSE_DETAIL,
                            "empty_response", null);
                    // On an empty response do not switch the token field; widen the budget instead.
                    break;
                }
                // Empty response: retry one more round with a larger max_tokens (same as the user plane).
                if (lastEmpty != null && attempt + 1 >= PROBE_TOKEN_LIMITS.length) {
                    return lastEmpty;
                }
            }
        } catch (ProbeTargetBlocked exc) {
            String detail = exc.getMessage() == null || exc.getMessage().isEmpty()
                    ? "target blocked" : exc.getMessage();
            return failure(ctx.latencyMs(), checkedUrl, null, detail, classifyConnectionError(null, detail, exc),
                    null);
        } catch (SocketTimeoutException exc) {
            String detail = "request timed out: " + messageOf(exc);
            return failure(ctx.latencyMs(), checkedUrl, null, detail, classifyConnectionError(null, detail, exc),
                    null);
        } catch (InvalidUrlException exc) {
            // Not an HTTPError in httpx; an invalid port etc. can still pass the schema checks and fail here.
            String detail = "invalid url: " + messageOf(exc);
            return failure(ctx.latencyMs(), checkedUrl, null, detail, classifyConnectionError(null, detail, exc),
                    null);
        } catch (IOException exc) {
            String detail = "request failed: " + messageOf(exc);
            LOG.debug("Model template probe to {} failed", checkedUrl, exc);
            return failure(ctx.latencyMs(), checkedUrl, null, detail, classifyConnectionError(null, detail, exc),
                    null);
        }

        if (lastEmpty != null) {
            return lastEmpty;
        }
        return failure(ctx.latencyMs(), checkedUrl, null, EMPTY_RESPONSE_DETAIL, "empty_response", null);
    }

    /**
     * On an ambiguous 401/403, corrects to {@code model_not_found} only when the catalog parses and clearly lacks
     * the model id.
     *
     * <p>A bare 2xx on {@code /models} is not taken as proof of a valid key (list endpoints give false positives):
     * when the catalog contains the model id or cannot be trusted the failure stays {@code auth}, so a wrong key is
     * not reported as a wrong model name.
     */
    private AuthRefinement refineAuthFailure(ProbeContext ctx, PinnedTarget target, Map<String, String> headers,
            ProbeFailure failure) {
        String modelId = failure.modelId();
        String errorCode = failure.errorCode();
        String detail = failure.detail();
        Integer statusCode = failure.statusCode();
        if (!"auth".equals(errorCode) || !(isCode(statusCode, 401) || isCode(statusCode, 403))) {
            return new AuthRefinement(errorCode, detail, "model_not_found".equals(errorCode) ? Boolean.FALSE : null);
        }
        if (hasExplicitAuthMarker(detail)) {
            return new AuthRefinement(errorCode, detail, null);
        }
        String needle = strip(modelId == null ? "" : modelId);
        if (needle.isEmpty()) {
            return new AuthRefinement(errorCode, detail, null);
        }
        Optional<Set<String>> catalogIds;
        try {
            catalogIds = fetchModelsCatalogIds(ctx, failure.apiBase(), target, headers);
        } catch (ProbeTargetBlocked | IOException exc) {
            LOG.debug("Model catalog lookup failed; keeping auth classification", exc);
            return new AuthRefinement(errorCode, detail, null);
        }
        if (catalogIds.isEmpty()) {
            return new AuthRefinement(errorCode, detail, null);
        }
        if (catalogIds.get().contains(needle)) {
            // The catalog lists the model yet the completion got 401: more likely a key/permission problem.
            return new AuthRefinement(errorCode, detail, null);
        }
        String refinedDetail = strip(detail);
        if (refinedDetail.isEmpty()) {
            refinedDetail = "model rejected by provider";
        }
        if (!refinedDetail.toLowerCase(Locale.ROOT).contains("model")) {
            refinedDetail = refinedDetail + "; model_id not listed in provider /models catalog";
        }
        return new AuthRefinement("model_not_found", truncate(refinedDetail, DETAIL_LIMIT), Boolean.FALSE);
    }

    /** GET /models and parse the catalog ids; empty for non-2xx or an untrustworthy catalog. */
    private Optional<Set<String>> fetchModelsCatalogIds(ProbeContext ctx, String apiBase, PinnedTarget probeTarget,
            Map<String, String> headers) throws IOException {
        String catalogUrl = normalizeModelApiBase(apiBase) + "/models";
        SplitUrl catalogParts;
        try {
            catalogParts = SplitUrl.parse(catalogUrl);
        } catch (IllegalArgumentException exc) {
            throw new InvalidUrlException(exc.getMessage(), exc);
        }
        Map<String, String> getHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (!"content-type".equals(entry.getKey().toLowerCase(Locale.ROOT))) {
                getHeaders.put(entry.getKey(), entry.getValue());
            }
        }
        PinnedTarget target = new PinnedTarget(catalogParts, probeTarget.port(), probeTarget.host(),
                probeTarget.address());
        PinnedResponse resp = sendPinned(ctx, "GET", target, getHeaders, null);
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return Optional.empty();
        }
        return parseModelsCatalogIds(resp.body());
    }

    // ------------------------------------------------------------------ pinned HTTP/1.1 transport

    /**
     * Sends one request to the admitted IP while {@code Host} and TLS SNI keep the original host name (DNS rebinding
     * protection). The response body is read up to {@link #MAX_PROBE_RESPONSE_BYTES}.
     *
     * @param ctx probe context (timeouts, TLS verification)
     * @param method HTTP method
     * @param target admitted target (URL parts, port, host, pinned address)
     * @param headers request headers
     * @param body request body, null for none
     * @return status code and body
     * @throws IOException on connect/read failures ({@link SocketTimeoutException} on timeouts)
     */
    protected PinnedResponse sendPinned(ProbeContext ctx, String method, PinnedTarget target,
            Map<String, String> headers, byte[] body) throws IOException {
        SplitUrl parts = target.parts();
        String requestTarget = parts.path().isEmpty() ? "/" : parts.path();
        if (!parts.query().isEmpty()) {
            requestTarget = requestTarget + "?" + parts.query();
        }
        if (hasIllegalUrlChars(requestTarget)) {
            throw new InvalidUrlException("Invalid non-printable or whitespace character in URL path");
        }
        Map<String, String> merged = new LinkedHashMap<>(headers);
        merged.put("Host", parts.netloc());
        if (body != null) {
            merged.put("Content-Length", Integer.toString(body.length));
        }
        merged.put("Connection", "close");
        byte[] head = buildRequestHead(method, requestTarget, merged);

        int timeoutMs = ctx.timeoutMillis();
        InetAddress ip = InetAddress.getByName(target.address());
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(ip, target.port()), timeoutMs);
            raw.setSoTimeout(timeoutMs);
            Socket socket = raw;
            if ("https".equals(parts.scheme())) {
                socket = wrapTls(raw, target, ctx.verifySsl());
            }
            try (Socket channel = socket) {
                OutputStream out = channel.getOutputStream();
                out.write(head);
                if (body != null) {
                    out.write(body);
                }
                out.flush();
                return readResponse(new BufferedInputStream(channel.getInputStream()), method);
            }
        }
    }

    private static byte[] buildRequestHead(String method, String requestTarget, Map<String, String> headers)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(requestTarget).append(" HTTP/1.1\r\n");
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (hasIllegalHeaderChars(name) || name.contains(":") || name.contains(" ")
                    || hasIllegalHeaderChars(value)) {
                throw new IOException("Illegal header name or value: " + name);
            }
            sb.append(name).append(": ").append(value).append("\r\n");
        }
        sb.append("\r\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static boolean hasIllegalHeaderChars(String text) {
        return text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\0') >= 0;
    }

    private static boolean hasIllegalUrlChars(String text) {
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch <= 0x20 || ch == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static SSLSocket wrapTls(Socket raw, PinnedTarget target, boolean verifySsl) throws IOException {
        SSLContext context;
        try {
            context = verifySsl ? SSLContext.getDefault() : trustAllContext();
        } catch (GeneralSecurityException exc) {
            LOG.warn("Cannot initialise TLS context for model probe", exc);
            throw new IOException("TLS context unavailable: " + exc.getMessage(), exc);
        }
        SSLSocketFactory factory = context.getSocketFactory();
        SSLSocket ssl = (SSLSocket) factory.createSocket(raw, target.host(), target.port(), true);
        SSLParameters params = ssl.getSSLParameters();
        // The URL host is an IP: keep the original domain as SNI, otherwise TLS / multi-tenant gateways fail.
        if (!isIpLiteral(target.host())) {
            params.setServerNames(List.of(new SNIHostName(target.host())));
        }
        if (verifySsl) {
            params.setEndpointIdentificationAlgorithm("HTTPS");
        }
        ssl.setSSLParameters(params);
        ssl.startHandshake();
        return ssl;
    }

    private static SSLContext trustAllContext() throws GeneralSecurityException {
        // Mirrors httpx verify=False (the Python default for model probes): no certificate verification.
        TrustManager[] trustAll = {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) {
                // verify_ssl=False: client certificates are not checked.
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) {
                // verify_ssl=False: server certificates are not checked.
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }};
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trustAll, new SecureRandom());
        return context;
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0) {
            return true;
        }
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || !octet.chars().allMatch(Character::isDigit)) {
                return false;
            }
        }
        return true;
    }

    private static PinnedResponse readResponse(InputStream in, String method) throws IOException {
        int status;
        Map<String, String> headers;
        do {
            String statusLine = readLine(in);
            String[] tokens = statusLine.split(" ", 3);
            if (tokens.length < 2 || !tokens[0].startsWith("HTTP/")) {
                throw new IOException("Malformed HTTP status line");
            }
            try {
                status = Integer.parseInt(tokens[1]);
            } catch (NumberFormatException exc) {
                throw new IOException("Malformed HTTP status code", exc);
            }
            headers = readHeaders(in);
        } while (status >= 100 && status < 200 && status != 101);

        if ("HEAD".equals(method) || status == 204 || status == 304 || status < 200) {
            return new PinnedResponse(status, new byte[0]);
        }
        String transferEncoding = headers.getOrDefault("transfer-encoding", "");
        if (transferEncoding.toLowerCase(Locale.ROOT).contains("chunked")) {
            return new PinnedResponse(status, readChunked(in));
        }
        String contentLength = headers.get("content-length");
        if (contentLength != null) {
            long length;
            try {
                length = Long.parseLong(contentLength.trim());
            } catch (NumberFormatException exc) {
                throw new IOException("Malformed Content-Length", exc);
            }
            return new PinnedResponse(status, readExactly(in, length));
        }
        return new PinnedResponse(status, readToEof(in));
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        while (true) {
            String line = readLine(in);
            if (line.isEmpty()) {
                return headers;
            }
            int colon = line.indexOf(':');
            if (colon > 0) {
                headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        while (true) {
            int ch = in.read();
            if (ch < 0) {
                throw new EOFException("Server disconnected without sending a complete response");
            }
            if (ch == '\n') {
                break;
            }
            if (ch != '\r') {
                buf.write(ch);
            }
            if (buf.size() > 65_536) {
                throw new IOException("HTTP header line too long");
            }
        }
        return buf.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            int ext = sizeLine.indexOf(';');
            String hex = (ext >= 0 ? sizeLine.substring(0, ext) : sizeLine).trim();
            long size;
            try {
                size = Long.parseLong(hex, 16);
            } catch (NumberFormatException exc) {
                throw new IOException("Malformed chunk size", exc);
            }
            if (size == 0) {
                readHeaders(in);
                return out.toByteArray();
            }
            appendLimited(out, readExactly(in, size));
            readLine(in);
        }
    }

    private static byte[] readExactly(InputStream in, long length) throws IOException {
        if (length > MAX_PROBE_RESPONSE_BYTES) {
            throw new ProbeTargetBlocked("probe response exceeds size limit");
        }
        byte[] data = in.readNBytes((int) length);
        if (data.length < length) {
            throw new EOFException("peer closed connection without sending complete message body");
        }
        return data;
    }

    private static byte[] readToEof(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read = in.read(chunk);
        while (read >= 0) {
            if (read > 0) {
                appendLimited(out, Arrays.copyOf(chunk, read));
            }
            read = in.read(chunk);
        }
        return out.toByteArray();
    }

    private static void appendLimited(ByteArrayOutputStream out, byte[] chunk) {
        if (out.size() + (long) chunk.length > MAX_PROBE_RESPONSE_BYTES) {
            throw new ProbeTargetBlocked("probe response exceeds size limit");
        }
        out.write(chunk, 0, chunk.length);
    }

    // ------------------------------------------------------------------ small Python-semantics helpers

    private static byte[] toJsonBytes(Map<String, Object> body) throws IOException {
        try {
            return MAPPER.writeValueAsBytes(body);
        } catch (JsonProcessingException exc) {
            throw new IOException("Cannot encode probe body", exc);
        }
    }

    private static Optional<Object> parseJson(String text) {
        try {
            return Optional.ofNullable(MAPPER.readValue(text, Object.class));
        } catch (JsonProcessingException exc) {
            // Python json.loads raised ValueError: the caller falls back to the raw text.
            return Optional.empty();
        }
    }

    private static String messageOf(Throwable exc) {
        return exc.getMessage() == null ? "" : exc.getMessage();
    }

    private static boolean isNonBlankString(Object value) {
        return value instanceof String text && !text.strip().isEmpty();
    }

    private static boolean pyTruthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0;
        }
        if (value instanceof String text) {
            return !text.isEmpty();
        }
        if (value instanceof Collection<?> collection) {
            return !collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    private static String pyStr(Object value) {
        if (value == null) {
            return "None";
        }
        if (value instanceof Boolean flag) {
            return flag ? "True" : "False";
        }
        return value.toString();
    }

    private static String pyStrOrEmpty(Object value) {
        return pyTruthy(value) ? pyStr(value) : "";
    }

    private static String strip(String text) {
        return text.strip();
    }

    private static String rstrip(String text, char ch) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == ch) {
            end--;
        }
        return text.substring(0, end);
    }

    /** Python {@code text[:limit]} counted in code points. */
    private static String truncate(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    private static List<String> concat(List<String> first, List<String> second) {
        List<String> out = new ArrayList<>(first);
        out.addAll(second);
        return List.copyOf(out);
    }

    private static List<Cidr> cidrs(String... specs) {
        List<Cidr> out = new ArrayList<>();
        for (String spec : specs) {
            out.add(Cidr.parse(spec));
        }
        return List.copyOf(out);
    }

    // ------------------------------------------------------------------ value types

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (per-probe timing and TLS settings).
     *
     * @param timeoutSec connect/read timeout in seconds (httpx applies the same value to each phase)
     * @param verifySsl whether certificates are verified
     * @param startedNanos monotonic start time
     */
    protected record ProbeContext(double timeoutSec, boolean verifySsl, long startedNanos) {
        int timeoutMillis() {
            return (int) Math.max(1L, Math.round(timeoutSec * 1000.0));
        }

        int latencyMs() {
            return (int) ((System.nanoTime() - startedNanos) / 1_000_000L);
        }
    }

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (admitted host and pinned address).
     *
     * @param parts split URL of the request
     * @param port connection port
     * @param host lower-cased host name without trailing dot (SNI and certificate checks)
     * @param address admitted IP address to connect to
     */
    protected record PinnedTarget(SplitUrl parts, int port, String host, String address) {
    }

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (status and limited body of a response).
     *
     * @param statusCode HTTP status code
     * @param body response body (at most {@link #MAX_PROBE_RESPONSE_BYTES})
     */
    protected record PinnedResponse(int statusCode, byte[] body) {
    }

    /** Port of manager_server/core/template/model_template_connectivity.py (non-2xx outcome before refinement). */
    private record ProbeFailure(String apiBase, String modelId, Integer statusCode, String detail,
            String errorCode) {
    }

    /** Port of manager_server/core/template/model_template_connectivity.py ({@code _refine_auth_failure} tuple). */
    private record AuthRefinement(String errorCode, String detail, Boolean modelIdFound) {
    }

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (Python {@code urlsplit} subset).
     *
     * @param original original URL text
     * @param scheme lower-cased scheme
     * @param netloc raw network location (used verbatim as the {@code Host} header)
     * @param hostname lower-cased host name without brackets, empty when missing
     * @param port explicit port or null
     * @param path path
     * @param query query string without {@code ?}
     */
    protected record SplitUrl(String original, String scheme, String netloc, String hostname, Integer port,
            String path, String query) {
        static SplitUrl parse(String url) {
            String rest = url;
            String scheme = "";
            int colon = rest.indexOf(':');
            if (colon > 0 && isSchemeText(rest.substring(0, colon))) {
                scheme = rest.substring(0, colon).toLowerCase(Locale.ROOT);
                rest = rest.substring(colon + 1);
            }
            String netloc = "";
            if (rest.startsWith("//")) {
                rest = rest.substring(2);
                int end = rest.length();
                for (char delim : new char[] {'/', '?', '#'}) {
                    int idx = rest.indexOf(delim);
                    if (idx >= 0 && idx < end) {
                        end = idx;
                    }
                }
                netloc = rest.substring(0, end);
                rest = rest.substring(end);
            }
            int hash = rest.indexOf('#');
            if (hash >= 0) {
                rest = rest.substring(0, hash);
            }
            String query = "";
            int question = rest.indexOf('?');
            if (question >= 0) {
                query = rest.substring(question + 1);
                rest = rest.substring(0, question);
            }
            String hostPort = netloc.substring(netloc.lastIndexOf('@') + 1);
            String hostname;
            String portText;
            if (hostPort.startsWith("[")) {
                int close = hostPort.indexOf(']');
                if (close < 0) {
                    throw new IllegalArgumentException("Invalid IPv6 URL");
                }
                hostname = hostPort.substring(1, close);
                String after = hostPort.substring(close + 1);
                portText = after.startsWith(":") ? after.substring(1) : "";
            } else {
                int portSep = hostPort.indexOf(':');
                hostname = portSep >= 0 ? hostPort.substring(0, portSep) : hostPort;
                portText = portSep >= 0 ? hostPort.substring(portSep + 1) : "";
            }
            Integer port = null;
            if (!portText.isEmpty()) {
                if (!portText.chars().allMatch(Character::isDigit)) {
                    throw new IllegalArgumentException("Port could not be cast to integer value as " + portText);
                }
                try {
                    port = Integer.parseInt(portText);
                } catch (NumberFormatException exc) {
                    throw new IllegalArgumentException("Port out of range 0-65535", exc);
                }
                if (port > 65_535) {
                    throw new IllegalArgumentException("Port out of range 0-65535");
                }
            }
            return new SplitUrl(url, scheme, netloc, hostname.toLowerCase(Locale.ROOT), port, rest, query);
        }

        private static boolean isSchemeText(String text) {
            if (!Character.isLetter(text.charAt(0))) {
                return false;
            }
            return text.chars().allMatch(ch -> Character.isLetterOrDigit(ch) || ch == '+' || ch == '-' || ch == '.');
        }
    }

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (an {@code ipaddress} network).
     *
     * @param network network address bytes
     * @param prefix prefix length
     */
    private record Cidr(byte[] network, int prefix) {
        static Cidr parse(String spec) {
            int slash = spec.indexOf('/');
            try {
                byte[] bytes = InetAddress.getByName(spec.substring(0, slash)).getAddress();
                if (bytes.length == 4 && spec.indexOf(':') >= 0) {
                    // "::ffff:0:0/96" collapses to IPv4 in Java; keep it as the IPv6 network ::ffff:0:0.
                    byte[] mapped = new byte[16];
                    mapped[10] = (byte) 0xff;
                    mapped[11] = (byte) 0xff;
                    System.arraycopy(bytes, 0, mapped, 12, 4);
                    bytes = mapped;
                }
                return new Cidr(bytes, Integer.parseInt(spec.substring(slash + 1)));
            } catch (UnknownHostException exc) {
                throw new IllegalStateException("Invalid CIDR literal " + spec, exc);
            }
        }

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (address[i] != network[i]) {
                    return false;
                }
            }
            int remaining = prefix % 8;
            if (remaining == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remaining)) & 0xFF;
            return (address[full] & mask) == (network[full] & mask);
        }
    }

    /**
     * Port of manager_server/core/template/model_template_connectivity.py (stands for {@code httpx.InvalidURL}).
     */
    public static final class InvalidUrlException extends IOException {
        private static final long serialVersionUID = 1L;

        /**
         * Creates the exception.
         *
         * @param message detail message
         */
        public InvalidUrlException(String message) {
            super(message);
        }

        /**
         * Creates the exception with a cause.
         *
         * @param message detail message
         * @param cause cause
         */
        public InvalidUrlException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
