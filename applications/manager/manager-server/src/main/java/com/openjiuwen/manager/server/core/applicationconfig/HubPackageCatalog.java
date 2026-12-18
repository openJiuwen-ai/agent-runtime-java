/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.applicationconfig;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.PyStrings;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Port of manager_server/core/application_config/hub_package_catalog.py.
 *
 * <p>Asks the Hub for its expert (agent template) and expert team (agent group) catalog, used to pick entries in
 * expert package templates. The request does not go through any cluster.
 *
 * @since 2026-12-18
 */
@Component
public class HubPackageCatalog {
    /**
     * Asset ids hidden from the enterprise catalog; the same list as the user-facing
     * {@code HIDDEN_HUB_ASSET_IDS}.
     */
    public static final Set<String> HIDDEN_HUB_ASSET_IDS = Set.of(
            "794db1bfe8884d6897d62d3584894a59", // HarmonyOS app development expert
            "f633b145c3ab4e42b89e36fa369b2c00", // Healthy living advisor
            "32c223d69b834c35b40bc3935c6f9f67", // Travel planning expert team
            "359f38ea0e77416b8d96d23ae2c12be5"); // Body management expert team

    private static final Logger LOG = LoggerFactory.getLogger(HubPackageCatalog.class);

    /** Python {@code _HUB_PLUGIN_TYPES}: (kind, Hub plugin_type) pairs, queried in this order. */
    private static final List<Map.Entry<String, String>> HUB_PLUGIN_TYPES = List.of(
            Map.entry("agent_template", "agent-template"),
            Map.entry("agent_group", "agent-group"));

    /** Python {@code _HUB_KIND_BY_PLUGIN_TYPE}. */
    private static final Map<String, String> HUB_KIND_BY_PLUGIN_TYPE = Map.of(
            "agent-template", "agent_template",
            "agent_template", "agent_template",
            "agent-group", "agent_group",
            "agent_group", "agent_group");

    private static final int HUB_PAGE_SIZE = 100;
    private static final int HUB_MAX_PAGES = 100;
    private static final String DEFAULT_HUB_BASE_URL = "https://swarmskills.openjiuwen.com";
    private static final double DEFAULT_TIMEOUT_SECONDS = 30.0;
    private static final Pattern URL_SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.\\-]*");

    private final Settings settings;
    private final ObjectMapper objectMapper;

    /**
     * Creates the bean.
     *
     * @param settings manager settings ({@code TEAM_SKILLS_HUB_*})
     * @param objectMapper JSON mapper used to parse Hub responses
     */
    public HubPackageCatalog(Settings settings, ObjectMapper objectMapper) {
        this.settings = settings;
        this.objectMapper = objectMapper;
    }

    private static boolean packageIdIsInvalid(String packageId) {
        if (packageId.isEmpty() || ".".equals(packageId) || "..".equals(packageId)
                || packageId.codePointCount(0, packageId.length()) > 128) {
            return true;
        }
        return packageId.contains("/") || packageId.contains("\\");
    }

    /**
     * Python {@code urlparse(raw)} scheme/netloc extraction: returns {scheme (lower case), netloc}.
     */
    private static String[] schemeAndNetloc(String raw) {
        int colon = raw.indexOf(':');
        if (colon <= 0 || !URL_SCHEME.matcher(raw.substring(0, colon)).matches()) {
            return new String[] {"", ""};
        }
        String scheme = raw.substring(0, colon).toLowerCase(Locale.ROOT);
        String rest = raw.substring(colon + 1);
        if (!rest.startsWith("//")) {
            return new String[] {scheme, ""};
        }
        String afterSlashes = rest.substring(2);
        int end = afterSlashes.length();
        for (char delimiter : new char[] {'/', '?', '#'}) {
            int idx = afterSlashes.indexOf(delimiter);
            if (idx >= 0 && idx < end) {
                end = idx;
            }
        }
        return new String[] {scheme, afterSlashes.substring(0, end)};
    }

    private static String rstripSlash(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    private String hubBaseUrl() {
        String raw = rstripSlash(strOrEmpty(settings.teamSkillsHubBaseUrl()).strip());
        if (raw.isEmpty()) {
            raw = DEFAULT_HUB_BASE_URL;
        }
        String[] parsed = schemeAndNetloc(raw);
        if (!("http".equals(parsed[0]) || "https".equals(parsed[0])) || parsed[1].isEmpty()) {
            throw new IllegalArgumentException("Hub base_url must be an absolute HTTP(S) URL");
        }
        return raw;
    }

    private static String strOrEmpty(Object value) {
        return PyCompat.truthy(value) ? PyCompat.str(value) : "";
    }

    private static String firstTruthyStr(Object... values) {
        for (Object value : values) {
            if (PyCompat.truthy(value)) {
                return PyCompat.str(value);
            }
        }
        return "";
    }

    /**
     * Python {@code _catalog_row}: converts one Hub item into a catalog row.
     *
     * @param kind catalog kind ({@code agent_template} / {@code agent_group})
     * @param item Hub plugin item
     * @return the row, empty when the item has another plugin type, an invalid id or a hidden id
     */
    static Optional<Map<String, Object>> catalogRow(String kind, Map<?, ?> item) {
        String pluginType = strOrEmpty(item.get("plugin_type")).strip().toLowerCase(Locale.ROOT);
        if (!pluginType.isEmpty() && !kind.equals(HUB_KIND_BY_PLUGIN_TYPE.get(pluginType))) {
            return Optional.empty();
        }
        String packageId = strOrEmpty(item.get("asset_id")).strip();
        if (packageIdIsInvalid(packageId) || HIDDEN_HUB_ASSET_IDS.contains(packageId)) {
            return Optional.empty();
        }
        String displayName = firstTruthyStr(item.get("display_name"), item.get("name"), packageId).strip();
        String version = firstTruthyStr(item.get("public_latest_version"), item.get("latest_version")).strip();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("kind", kind);
        row.put("id", packageId);
        row.put("display_name", displayName.isEmpty() ? packageId : displayName);
        row.put("version", version);
        row.put("description", strOrEmpty(item.get("short_desc")).strip());
        return Optional.of(row);
    }

    /**
     * Python {@code int(value)} raising like {@code ValueError}/{@code TypeError}.
     */
    private static long pyInt(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? 1L : 0L;
        }
        return PyCompat.pyIntConvert(value)
                .orElseThrow(() -> new IllegalArgumentException(
                        "invalid literal for int() with base 10: " + PyCompat.repr(value)))
                .longValue();
    }

    private static String query(String pluginType, int page) {
        return "plugin_type=" + URLEncoder.encode(pluginType, StandardCharsets.UTF_8)
                + "&page=" + page + "&page_size=" + HUB_PAGE_SIZE;
    }

    private Map<?, ?> hubPluginPage(HttpClient client, Duration timeout, String baseUrl, String pluginType, int page)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/plugins?" + query(pluginType, page)))
                .timeout(timeout)
                .GET()
                .build();
        HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("Hub API HTTP " + response.statusCode());
        }
        Object payload = objectMapper.readValue(response.body(), Object.class);
        if (!(payload instanceof Map)) {
            throw new IllegalStateException("Hub API response is not an object");
        }
        Map<?, ?> body = (Map<?, ?>) payload;
        long code = pyInt(body.containsKey("code") ? body.get("code") : 200);
        if (code != 200) {
            throw new IllegalStateException("Hub API returned a failure code");
        }
        Object data = body.get("data");
        if (!(data instanceof Map) || !(((Map<?, ?>) data).get("items") instanceof List)) {
            throw new IllegalStateException("Hub API response is missing items");
        }
        return (Map<?, ?>) data;
    }

    private static Optional<Long> reportedTotal(Object reported) {
        if (reported == null || "".equals(reported)) {
            return Optional.empty();
        }
        try {
            return Optional.of(pyInt(reported));
        } catch (IllegalArgumentException exc) {
            // Python: except (TypeError, ValueError) -> total = None
            return Optional.empty();
        }
    }

    private List<Map<String, Object>> listHubKind(
            HttpClient client, Duration timeout, String baseUrl, String kind, String pluginType)
            throws IOException, InterruptedException {
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int page = 1;
        while (page <= HUB_MAX_PAGES) {
            Map<?, ?> data = hubPluginPage(client, timeout, baseUrl, pluginType, page);
            List<?> rawItems = (List<?>) data.get("items");
            for (Object item : rawItems) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Optional<Map<String, Object>> row = catalogRow(kind, (Map<?, ?>) item);
                if (row.isEmpty() || seen.contains((String) row.get().get("id"))) {
                    continue;
                }
                seen.add((String) row.get().get("id"));
                rows.add(row.get());
            }
            Optional<Long> total = reportedTotal(data.get("total"));
            if (rawItems.isEmpty()) {
                break;
            }
            if (total.isEmpty()) {
                if (rawItems.size() < HUB_PAGE_SIZE) {
                    break;
                }
            } else if ((long) page * HUB_PAGE_SIZE >= total.get()) {
                break;
            }
            page++;
        }
        return rows;
    }

    private HttpClient buildClient(Duration timeout) throws GeneralSecurityException {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(timeout)
                // trust_env=False: ignore proxy settings from the environment.
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER);
        if (!settings.teamSkillsHubVerifySsl()) {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new TrustAllManager()}, new SecureRandom());
            builder.sslContext(context);
        }
        return builder.build();
    }

    /**
     * Asks the Hub platform for the expert and expert-team catalog, without going through any cluster. On failure
     * returns an empty list and an error description. Python {@code fetch_platform_package_catalog}.
     *
     * @return {@code {"items": [...], "error": ""}} or {@code {"items": [], "error": "catalog unavailable"}}
     */
    public Map<String, Object> fetchPlatformPackageCatalog() {
        List<Map<String, Object>> items = new ArrayList<>();
        try {
            String baseUrl = hubBaseUrl();
            Object configured = settings.teamSkillsHubTimeout();
            double seconds = PyCompat.truthy(configured) ? ((Number) configured).doubleValue()
                    : DEFAULT_TIMEOUT_SECONDS;
            Duration timeout = Duration.ofNanos((long) (seconds * 1_000_000_000L));
            HttpClient client = buildClient(timeout);
            for (Map.Entry<String, String> entry : HUB_PLUGIN_TYPES) {
                items.addAll(listHubKind(client, timeout, baseUrl, entry.getKey(), entry.getValue()));
            }
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            LOG.warn("[hub_package_catalog] hub catalog request failed", exc);
            return unavailable();
        } catch (Exception exc) {
            // Top-level boundary mirroring Python "except Exception": any failure yields an empty catalog.
            LOG.warn("[hub_package_catalog] hub catalog request failed", exc);
            return unavailable();
        }
        items.sort(Comparator
                .comparing((Map<String, Object> row) -> (String) row.get("kind"), PyStrings.CODE_POINT_ORDER)
                .thenComparing(row -> (String) row.get("id"), PyStrings.CODE_POINT_ORDER));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("error", "");
        return out;
    }

    private static Map<String, Object> unavailable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", new ArrayList<>());
        out.put("error", "catalog unavailable");
        return out;
    }

    /**
     * Trust manager used when {@code TEAM_SKILLS_HUB_VERIFY_SSL=false} (httpx {@code verify=False}): accepts any
     * certificate and skips host name verification.
     */
    private static final class TrustAllManager extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) {
            // Verification disabled by configuration.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, java.net.Socket socket) {
            // Verification disabled by configuration.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // Verification disabled by configuration.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // Verification disabled by configuration.
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
            // Verification disabled by configuration.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // Verification disabled by configuration.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
