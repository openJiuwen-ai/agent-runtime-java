/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Reads the connectors of one hub, directly or from memory.
 *
 * <p>The list from memory never waits for the hub, as in the Python kernel: it says how old it is and whether a newer
 * one is on its way, and the WebUI asks again. Unlike there it is kept for minutes only and not on disk, because the
 * addresses of the icons expire; Python stores a reduced copy of every icon instead.
 *
 * @since 2026-12-28
 */
final class McpHubCatalog {
    /** The hub signs icon addresses for about five minutes. */
    static final Duration FRESH = Duration.ofMinutes(3);

    /** Older lists are not shown at all. */
    static final Duration USABLE = Duration.ofHours(24);

    private static final Logger log = LoggerFactory.getLogger(McpHubCatalog.class);
    private static final String PLUGINS = "/api/v1/plugins";
    private static final int PAGE_SIZE = 100;
    private static final int MAX_PAGES = 100;
    private static final int MAX_BACKOFF_STEPS = 6;
    private static final long FIRST_BACKOFF_MILLIS = 5_000L;
    private static final long MAX_BACKOFF_MILLIS = 300_000L;

    private final McpHub hub;
    private final Executor loader;
    private final Clock clock;
    private final Object lock = new Object();
    private Listing kept;
    private long keptAt;
    private boolean isLoading;
    private int failures;
    private long retryAt;

    /**
     * Creates the catalog.
     *
     * @param hub the hub
     * @param loader runs the loads of the list kept in memory
     * @param clock current time
     */
    McpHubCatalog(McpHub hub, Executor loader, Clock clock) {
        this.hub = hub;
        this.loader = loader;
        this.clock = clock;
    }

    /**
     * Connectors of the hub.
     *
     * @param assets the connectors in the order of the hub
     * @param total number the hub knows
     * @param isTruncated whether the hub has more than were read
     */
    record Listing(List<McpHubAsset> assets, int total, boolean isTruncated) {
    }

    /**
     * The list from memory.
     *
     * @param assets the connectors, empty when there is no list yet
     * @param state the {@code cache} object of the answer
     */
    record Cached(List<McpHubAsset> assets, Map<String, Object> state) {
    }

    /**
     * What is needed to download one version.
     *
     * @param name package name, may be empty
     * @param version version
     * @param url address of the package
     * @param checksum SHA-256, may be empty
     */
    record Artifact(String name, String version, String url, String checksum) {
    }

    /**
     * Asks the hub for connectors.
     *
     * @param query words to search for, empty for all connectors
     * @return the connectors
     * @throws HubFailure when the hub fails
     */
    Listing search(String query) {
        List<McpHubAsset> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int total = 0;
        for (int page = 1; page <= MAX_PAGES; page++) {
            Map<String, Object> answer = page(query, page);
            List<Map<?, ?>> items = items(answer);
            boolean hasProgress = false;
            for (Map<?, ?> item : items) {
                if (seen.add(McpServerDefinition.text(item.get("asset_id")))) {
                    hasProgress = true;
                    McpHubAsset.of(item, hub.baseUrl()).ifPresent(found::add);
                }
            }
            if (!items.isEmpty() && !hasProgress) {
                throw malformed("Hub MCP pagination page " + page + " made no progress");
            }
            total = Math.max(total, answer.get("total") instanceof Number number ? number.intValue() : seen.size());
            if (items.isEmpty() || seen.size() >= total) {
                return new Listing(List.copyOf(found), total, false);
            }
        }
        return new Listing(List.copyOf(found), total, true);
    }

    /**
     * Returns the list of all connectors from memory and has it loaded when it is missing or old.
     *
     * @param isForced whether to load it in any case
     * @return the list with its state
     */
    Cached cached(boolean isForced) {
        startLoad(isForced);
        synchronized (lock) {
            long age = clock.millis() - keptAt;
            if (kept != null && age > USABLE.toMillis()) {
                kept = null;
            }
            boolean isFresh = kept != null && age < FRESH.toMillis();
            String state;
            if (kept == null) {
                state = failures > 0 ? "error" : "miss";
            } else {
                state = isFresh && failures == 0 ? "fresh" : "stale";
            }
            Map<String, Object> cache = new LinkedHashMap<>();
            cache.put("state", state);
            cache.put("refreshing", isLoading);
            cache.put("updated_at", kept == null ? null : BigDecimal.valueOf(keptAt, 3).doubleValue());
            cache.put("complete", kept != null && !kept.isTruncated());
            cache.put("has_more", kept == null || kept.isTruncated());
            if (failures > 0) {
                cache.put("error", "refresh_failed");
            }
            if (kept == null) {
                return new Cached(List.of(), cache);
            }
            cache.put("total", kept.total());
            // The address of an old icon has expired; the WebUI would not try the icon again after one failure.
            return new Cached(isFresh ? kept.assets() : kept.assets().stream().map(McpHubAsset::withoutIcon).toList(),
                    cache);
        }
    }

    private void startLoad(boolean isForced) {
        synchronized (lock) {
            long now = clock.millis();
            boolean isNeeded = isForced || kept == null || now - keptAt >= FRESH.toMillis();
            if (!isNeeded || isLoading || now < retryAt) {
                return;
            }
            isLoading = true;
        }
        try {
            loader.execute(this::load);
        } catch (RejectedExecutionException e) {
            // The process is shutting down.
            log.debug("Connector list not loaded: no thread");
            finishLoad(null);
        }
    }

    private void load() {
        Listing loaded = null;
        try {
            loaded = search("");
        } catch (HubFailure e) {
            log.warn("Connector list of the hub cannot be loaded, code={} status={}", e.code(), e.status());
        } finally {
            finishLoad(loaded);
        }
    }

    private void finishLoad(Listing loaded) {
        synchronized (lock) {
            isLoading = false;
            if (loaded != null) {
                kept = loaded;
                keptAt = clock.millis();
                failures = 0;
                retryAt = 0;
            } else {
                retryAt = clock.millis() + Math.min(MAX_BACKOFF_MILLIS,
                        FIRST_BACKOFF_MILLIS << Math.min(failures, MAX_BACKOFF_STEPS));
                failures++;
            }
        }
    }

    /**
     * Reads one connector in its latest public version.
     *
     * @param id asset id
     * @return the connector
     * @throws HubFailure when the hub does not know it or fails
     */
    McpHubAsset asset(String id) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("asset_id", id);
        query.put("page", 1);
        query.put("page_size", PAGE_SIZE);
        query.put("plugin_type", McpHubAsset.TYPE);
        McpHubAsset listed = items(hub.get(PLUGINS, query)).stream()
                .filter(item -> id.equals(McpServerDefinition.text(item.get("asset_id")))).findFirst()
                .flatMap(item -> McpHubAsset.of(item, hub.baseUrl()))
                .orElseThrow(() -> new HubFailure(HubFailure.NOT_FOUND, "SkillHub asset not found: " + id, 0, null));
        if (listed.version().isEmpty()) {
            throw malformed("Hub asset has no public version: " + id);
        }
        Map<String, Object> version = hub.get(PLUGINS + "/" + encode(id) + "/versions/" + encode(listed.version()),
                Map.of());
        McpHubAsset detail = McpHubAsset.of(version, hub.baseUrl())
                .orElseThrow(() -> malformed("Hub asset type mismatch"));
        if (!detail.id().equals(id) || !detail.version().equals(listed.version())) {
            throw malformed("Hub version identity mismatch");
        }
        return listed.with(detail);
    }

    /**
     * Reads one connector by its asset id or, when there is none, by its exact package name.
     *
     * @param idOrName asset id or package name
     * @return the connector
     * @throws HubFailure when the hub knows neither or fails
     */
    McpHubAsset find(String idOrName) {
        try {
            return asset(idOrName);
        } catch (HubFailure e) {
            if (!HubFailure.NOT_FOUND.equals(e.code())) {
                throw e;
            }
            Optional<McpHubAsset> named = items(page(idOrName, 1)).stream()
                    .flatMap(item -> McpHubAsset.of(item, hub.baseUrl()).stream())
                    .filter(asset -> asset.name().equals(idOrName)).findFirst();
            return asset(named.orElseThrow(() -> e).id());
        }
    }

    /**
     * Asks for the package of one version.
     *
     * @param id asset id
     * @param version version
     * @return where the package is
     * @throws HubFailure when the hub does not know it or fails
     */
    Artifact artifact(String id, String version) {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("is_cli_download", false);
        query.put("version", version);
        Map<String, Object> data = hub.get("/api/v1/artifacts/" + encode(id), query);
        if (!id.equals(McpServerDefinition.text(data.get("asset_id")))) {
            throw malformed("Hub artifact asset_id mismatch");
        }
        if (!version.equals(McpServerDefinition.text(data.get("version")))) {
            throw malformed("Hub artifact version mismatch");
        }
        if (!McpHubAsset.isConnector(data)) {
            throw malformed("Hub asset type mismatch");
        }
        String url = McpServerDefinition.text(data.get("download_url"));
        if (url.isEmpty()) {
            throw malformed("Hub payload missing download_url");
        }
        return new Artifact(McpServerDefinition.text(data.get("name")), version, url,
                McpServerDefinition.text(data.get("checksum_sha256")));
    }

    private Map<String, Object> page(String query, int page) {
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("plugin_type", McpHubAsset.TYPE);
        parameters.put("page", page);
        parameters.put("page_size", PAGE_SIZE);
        if (!query.isEmpty()) {
            parameters.put("search_keyword", query);
        }
        return hub.get(PLUGINS, parameters);
    }

    private static List<Map<?, ?>> items(Map<String, Object> answer) {
        if (!(answer.get("items") instanceof Collection<?> given)) {
            throw malformed("Hub payload missing items");
        }
        List<Map<?, ?>> result = new ArrayList<>();
        given.forEach(item -> {
            if (item instanceof Map<?, ?> object) {
                result.add(object);
            }
        });
        return result;
    }

    private static HubFailure malformed(String message) {
        return new HubFailure(HubFailure.MALFORMED, message, 0, null);
    }

    private static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
