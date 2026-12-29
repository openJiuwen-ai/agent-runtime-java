/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.harness.tools.WebFreeSearchTool;
import com.openjiuwen.harness.tools.web.WebHttpResponse;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Harness-owned provider order; agent-core retains the direct DDG/Bing parsers.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 */
final class FreeSearchFallback {
    private static final String DDG = "duckduckgo";
    private static final String JINA = "duckduckgo-jina";
    private static final String BING = "bing";
    private static final Pattern MARKDOWN_LINK = Pattern.compile(
            "(?<!!)\\[([^\\]\\n]+)\\]\\((https?://[^\\s)]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]*>");

    private FreeSearchFallback() {
    }

    /** One HTTP exchange against a search provider, replaceable in tests. */
    @FunctionalInterface
    interface Fetcher {
        /**
         * Sends one HTTP request to a search provider.
         *
         * @param method the HTTP method of the request
         * @param url the URL of the request
         * @return the response of the provider
         * @throws IOException when the exchange fails
         */
        WebHttpResponse fetch(String method, String url) throws IOException;
    }

    static Map<String, Object> search(String query, int limit, Map<String, String> environment, Fetcher fetcher) {
        if (query == null || query.isBlank()) {
            return ToolSupport.failure("INVALID_ARGUMENT", "Search query cannot be empty");
        }
        List<String> engines = new ArrayList<>();
        if (!"false".equalsIgnoreCase(environment.getOrDefault("FREE_SEARCH_DDG_ENABLED", "true"))) {
            engines.add(DDG);
            engines.add(JINA);
        }
        if ("true".equalsIgnoreCase(environment.getOrDefault("FREE_SEARCH_BING_ENABLED", "false"))) {
            engines.add(BING);
        }
        if (engines.isEmpty()) {
            return ToolSupport.failure("SEARCH_DISABLED", "All free search engines are disabled");
        }
        List<Map<String, Object>> attempts = new ArrayList<>();
        for (String engine : engines) {
            checkCancelled();
            Attempt attempt = attempt(engine, query, Math.max(1, Math.min(limit, 20)), environment, fetcher);
            attempts.add(Map.of("engine", engine, "status", attempt.code(), "http_status", attempt.httpStatus()));
            if ("OK".equals(attempt.code())) {
                Map<String, Object> result = ToolSupport.success(attempt.text());
                result.put("engine", engine);
                result.put("attempts", List.copyOf(attempts));
                return result;
            }
        }
        Map<String, Object> result = new LinkedHashMap<>(ToolSupport.failure(failureCode(attempts),
                "Free search failed: no enabled provider returned usable results"));
        result.put("attempts", List.copyOf(attempts));
        return result;
    }

    private static Attempt attempt(String engine, String query, int limit,
            Map<String, String> environment, Fetcher fetcher) {
        try {
            WebHttpResponse response = fetcher.fetch("GET", target(engine, query, environment));
            checkCancelled();
            String code = responseCode(response);
            if (!"OK".equals(code)) {
                return new Attempt(code, response.statusCode(), "");
            }
            String text = JINA.equals(engine) ? parseJina(response.text(), limit)
                    : parseCore(engine, query, limit, response);
            return new Attempt(text.isEmpty() ? "SEARCH_NO_USABLE_RESULTS" : "OK", response.statusCode(), text);
        } catch (IOException error) {
            checkCancelled();
            return new Attempt("SEARCH_NETWORK_ERROR", 0, "");
        } catch (IllegalArgumentException error) {
            // Never expose configured proxy credentials, query strings or remote response bodies in errors.
            return new Attempt("SEARCH_INVALID_RESPONSE_OR_CONFIG", 0, "");
        }
    }

    private static String target(String engine, String query, Map<String, String> environment) {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        if (JINA.equals(engine)) {
            // Fixed upstream target: a configured DDG override must not turn Reader into an arbitrary URL proxy.
            return "https://r.jina.ai/http://duckduckgo.com/html/?q=" + encoded;
        }
        if (BING.equals(engine)) {
            return "https://www.bing.com/search?q=" + encoded;
        }
        String base = environment.getOrDefault("FREE_SEARCH_DDG_URL", "https://html.duckduckgo.com/html/").strip();
        if (base.isEmpty()) {
            base = "https://html.duckduckgo.com/html/";
        }
        return base + (base.contains("?") ? "&" : "?") + "q=" + encoded;
    }

    private static String responseCode(WebHttpResponse response) {
        String page = response.text().toLowerCase(Locale.ROOT);
        if (response.statusCode() == 429) {
            return "SEARCH_RATE_LIMITED";
        }
        if (response.statusCode() == 202 || response.statusCode() == 418
                || page.contains("/anomaly.js") || page.contains("challenge-form")
                || page.contains("confirm this search was made by a human")) {
            return "SEARCH_BLOCKED";
        }
        if (response.statusCode() != 200) {
            return "SEARCH_NETWORK_ERROR";
        }
        if (page.contains("no results found") || page.contains("no results.")
                || page.contains("there are no results for")) {
            return "SEARCH_NO_RESULTS";
        }
        return "OK";
    }

    private static String parseCore(String engine, String query, int limit, WebHttpResponse response) {
        Map<String, String> flags = Map.of("FREE_SEARCH_DDG_ENABLED", Boolean.toString(DDG.equals(engine)),
                "FREE_SEARCH_BING_ENABLED", Boolean.toString(BING.equals(engine)));
        String result = new WebFreeSearchTool((method, url) -> response, flags, "cn").invoke(query, limit);
        return result.startsWith("[ERROR]") ? "" : result;
    }

    private static String parseJina(String markdown, int limit) {
        List<String> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Matcher links = MARKDOWN_LINK.matcher(markdown);
        while (rows.size() < limit && links.find()) {
            String title = HTML_TAG.matcher(links.group(1)).replaceAll("").strip();
            if (title.isEmpty() || title.startsWith("Image ")) {
                continue;
            }
            String url = decodeResultUrl(links.group(2));
            if (!url.isEmpty() && seen.add(url)) {
                rows.add("- " + title + " | " + url + " | ");
            }
        }
        return rows.isEmpty() ? "" : "Free search results (DuckDuckGo via jina.ai)\n" + String.join("\n", rows);
    }

    private static String decodeResultUrl(String href) {
        try {
            URI original = URI.create(href.replace("&amp;", "&"));
            String decoded = original.toString();
            if (isDomain(original.getHost(), "duckduckgo.com") && original.getRawQuery() != null) {
                for (String parameter : original.getRawQuery().split("&")) {
                    if (parameter.startsWith("uddg=")) {
                        decoded = URLDecoder.decode(parameter.substring(5), StandardCharsets.UTF_8);
                        break;
                    }
                }
            }
            URI target = URI.create(decoded);
            if (target.getHost() == null || target.getUserInfo() != null
                    || !("https".equalsIgnoreCase(target.getScheme()) || "http".equalsIgnoreCase(target.getScheme()))
                    || isDomain(target.getHost(), "duckduckgo.com") || isDomain(target.getHost(), "jina.ai")) {
                return "";
            }
            // Results are not fetched here. Opening them always goes through safeFetch's DNS/redirect checks.
            return target.toString();
        } catch (IllegalArgumentException error) {
            return "";
        }
    }

    private static boolean isDomain(String host, String domain) {
        return host != null && (host.equalsIgnoreCase(domain)
                || host.toLowerCase(Locale.ROOT).endsWith("." + domain));
    }

    private static String failureCode(List<Map<String, Object>> attempts) {
        for (String code : List.of("SEARCH_RATE_LIMITED", "SEARCH_BLOCKED", "SEARCH_NETWORK_ERROR",
                "SEARCH_INVALID_RESPONSE_OR_CONFIG", "SEARCH_NO_USABLE_RESULTS", "SEARCH_NO_RESULTS")) {
            if (attempts.stream().anyMatch(attempt -> code.equals(attempt.get("status")))) {
                return code;
            }
        }
        return "SEARCH_NO_USABLE_RESULTS";
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Free search cancelled");
        }
    }

    private record Attempt(String code, int httpStatus, String text) {
    }
}
