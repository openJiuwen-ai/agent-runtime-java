/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.tools.WebFetchWebpageTool;
import com.openjiuwen.harness.tools.WebFreeSearchTool;
import com.openjiuwen.harness.tools.web.WebHttpResponse;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Network tools with timeout, response-size and SSRF guardrails.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 *
 * @since 2026-12-21
 */
public final class WebToolProvider implements HarnessToolProvider {
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final Pattern SCRIPT_STYLE = Pattern.compile(
            "<(script|style)[^>]*>.*?</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern TAGS = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    @Override
    public String id() {
        return "harness.web";
    }

    @Override
    public int order() {
        return 20;
    }

    @Override
    public List<Tool> createTools(HarnessToolContext context) {
        WebFetchWebpageTool fetch = new WebFetchWebpageTool(
                (method, url) -> safeFetch(method, url, context.environment()), "cn");
        List<Tool> result = new ArrayList<>();
        result.add(ToolSupport.function("harness.web.fetch", "web_fetch_webpage",
                "Fetch one public HTTP(S) page. Private, loopback and link-local destinations are rejected.",
                ToolSupport.schema(Map.of("url", ToolSupport.stringProperty("Public HTTP(S) URL")), List.of("url")),
                input -> ToolSupport.result(fetch.invoke(ToolSupport.text(input.get("url"))))));
        if (WebFreeSearchTool.isFreeSearchEnabled(context.environment())) {
            result.add(ToolSupport.function("harness.web.search", "web_free_search",
                    "Search the public web using an enabled free search provider.",
                    ToolSupport.schema(Map.of("query", ToolSupport.stringProperty("Search query"),
                            "max_results", ToolSupport.integerProperty("Maximum results", 1, 20)),
                            List.of("query")),
                    input -> search(ToolSupport.text(input.get("query")),
                            ToolSupport.integer(input.get("max_results"), 5, 1, 20), context.environment())));
        }
        return List.copyOf(result);
    }

    static Map<String, Object> search(String query, int limit, Map<String, String> environment) {
        Map<String, String> searchEnvironment = new LinkedHashMap<>(environment);
        String configuredProxy = environment.getOrDefault("FREE_SEARCH_PROXY_URL", "").strip();
        if (!configuredProxy.isEmpty()) {
            searchEnvironment.put("HTTP_PROXY", configuredProxy);
            searchEnvironment.put("HTTPS_PROXY", configuredProxy);
        }
        return search(query, limit, environment, (method, url) -> safeFetch(method, url, searchEnvironment));
    }

    static Map<String, Object> search(String query, int limit, Map<String, String> environment,
            FreeSearchFallback.Fetcher fetcher) {
        return FreeSearchFallback.search(query, limit, environment, fetcher);
    }

    static WebHttpResponse safeFetch(String method, String rawUrl) throws IOException {
        return safeFetch(method, rawUrl, Map.of());
    }

    static WebHttpResponse safeFetch(String method, String rawUrl, Map<String, String> environment)
            throws IOException {
        String destination = rawUrl;
        for (int redirect = 0; redirect <= 5; redirect++) {
            URI uri = validatePublicUri(destination);
            HttpURLConnection connection = (HttpURLConnection) uri.toURL().openConnection(proxy(uri, environment));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod(method == null || method.isBlank() ? "GET" : method);
            connection.setConnectTimeout(timeout(environment, "WEB_CONNECT_TIMEOUT_MS", 5_000));
            connection.setReadTimeout(timeout(environment, "WEB_READ_TIMEOUT_MS", 10_000));
            connection.setRequestProperty("User-Agent", "JiuwenSwarm-Java/0.2.5");
            try {
                int status = connection.getResponseCode();
                if (List.of(301, 302, 303, 307, 308).contains(status)) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) {
                        throw new IllegalArgumentException("redirect has no location");
                    }
                    destination = uri.resolve(location).toString();
                    continue;
                }
                byte[] bytes;
                try (InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream()) {
                    bytes = stream == null ? new byte[0] : stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                }
                if (bytes.length > MAX_RESPONSE_BYTES) {
                    throw new IllegalArgumentException("web response exceeds 2 MiB");
                }
                String contentType = connection.getContentType();
                return new WebHttpResponse(status,
                        normalizeText(new String(bytes, StandardCharsets.UTF_8), contentType));
            } finally {
                connection.disconnect();
            }
        }
        throw new IllegalArgumentException("too many web redirects");
    }

    /**
     * Mirrors Python's webpage text normalization: HTML scripts/styles and tags are removed and
     * whitespace collapsed, so tool results and persisted history stay bounded like the Python tool.
     *
     * @param raw raw response body text, may be null
     * @param contentType response content type, may be null
     * @return normalized text
     */
    static String normalizeText(String raw, String contentType) {
        String text = raw == null ? "" : raw;
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("html")) {
            text = SCRIPT_STYLE.matcher(text).replaceAll(" ");
            text = TAGS.matcher(text).replaceAll(" ");
        }
        return WHITESPACE.matcher(text).replaceAll(" ").trim();
    }

    private static int timeout(Map<String, String> environment, String key, int fallback) {
        return ToolSupport.integer(environment.get(key), fallback, 100, 60_000);
    }

    private static Proxy proxy(URI target, Map<String, String> environment) {
        String exclusions = environment.getOrDefault("NO_PROXY", environment.getOrDefault("no_proxy", ""));
        for (String entry : exclusions.split(",")) {
            String host = entry.strip();
            if ("*".equals(host) || target.getHost().equalsIgnoreCase(host)
                    || (host.startsWith(".") && target.getHost().endsWith(host))) {
                return Proxy.NO_PROXY;
            }
        }
        String key = "https".equalsIgnoreCase(target.getScheme()) ? "HTTPS_PROXY" : "HTTP_PROXY";
        String configured = environment.getOrDefault(key, environment.getOrDefault(key.toLowerCase(Locale.ROOT), ""));
        if (configured.isBlank()) {
            return Proxy.NO_PROXY;
        }
        URI proxy = URI.create(configured);
        if (!"http".equalsIgnoreCase(proxy.getScheme()) || proxy.getHost() == null || proxy.getUserInfo() != null) {
            throw new IllegalArgumentException("proxy must be an HTTP proxy without embedded credentials");
        }
        return new Proxy(Proxy.Type.HTTP,
                new InetSocketAddress(proxy.getHost(), proxy.getPort() < 0 ? 80 : proxy.getPort()));
    }

    static URI validatePublicUri(String rawUrl) throws IOException {
        String normalized = rawUrl == null ? "" : rawUrl.strip().replace(" ", "%20");
        URI uri = URI.create(normalized);
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("only public HTTP(S) URLs without user info are allowed");
        }
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            if (isNonPublicAddress(address)) {
                throw new IllegalArgumentException("private or local network destinations are not allowed");
            }
        }
        return uri;
    }

    private static boolean isNonPublicAddress(InetAddress address) {
        return address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()
                || (address.getAddress().length == 16 && (address.getAddress()[0] & 0xfe) == 0xfc);
    }
}
