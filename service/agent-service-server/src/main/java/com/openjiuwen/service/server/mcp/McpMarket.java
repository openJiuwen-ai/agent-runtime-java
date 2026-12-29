/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubAccess;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.mcp.McpToolInfo;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.server.extension.ExtensionPaths;
import com.openjiuwen.service.server.extension.SourceConfigs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The connector store: packages of the hub and of configured sources, their installation and their description.
 *
 * <p>The editions differ as in the Python kernel. The personal one shows its packages and the public hub in one list. A
 * tenant of the enterprise edition, recognised by a scope that is not empty, asks for the list of one source, and its
 * own view also has the servers an administrator preset.
 *
 * @since 2026-12-28
 */
public final class McpMarket {
    private static final Logger log = LoggerFactory.getLogger(McpMarket.class);
    private static final String INSTALL = "mcp.install";
    private static final String SHOW = "mcp.show";
    private static final String ID_REQUIRED = "mcp id or name is required";
    private static final String CONNECT_FAILED = "connect_failed";
    private static final long MAX_PACKAGE_BYTES = 50L * 1024 * 1024;
    private static final long IDLE_SECONDS = 30L;

    /** Filters that ask for the store; others are refused in the enterprise edition. */
    private static final Set<String> STORE_FILTERS = Set.of("", "hub", "plaza", "builtin", "builtin+hub");

    /** Values of {@code source} by which the WebUI asks for the user's own connector and not for a preset one. */
    private static final Set<String> OWN_SOURCES = Set.of("hub", "local", "customize", "custom");

    /** Fields of an installed package that replace those of the same connector in the list of a source. */
    private static final List<String> INSTALLED_FIELDS = List.of("package_name", "name", "connection_state",
            "integration_type", "has_bundled_skills", "category", "display_name", "display_name_i18n", "description",
            "description_i18n", "icon", "installed", "installedVersion");

    private final McpHub hub;
    private final Function<McpSources.Source, McpHub> sourceHubs;
    private final SourceConfigs sources;
    private final Function<String, String> environment;
    private final Function<E2ARequestContext, List<Map<String, Object>>> presets;
    private final McpInstaller.Unpacking unpacking;
    private final Clock clock;
    private final McpHubCatalog catalog;

    /**
     * Creates the store.
     *
     * @param hub access to the hub
     * @param downloads downloads packages
     * @param sources the sources an administrator configured
     * @param environment environment lookup, for addresses of sources given as {@code env://NAME}
     * @param presets finds the servers an administrator preset for the instance of a request, empty in the personal
     *     edition
     */
    public McpMarket(HubAccess hub, ArtifactDownloads downloads, SourceConfigs sources,
            Function<String, String> environment, Function<E2ARequestContext, List<Map<String, Object>>> presets) {
        this(McpHub.of(hub, downloads, () -> hub.downloadPolicy(MAX_PACKAGE_BYTES)),
                source -> McpHub.of(hub.withBaseUrl(source.endpoint()), downloads, source::downloads), sources,
                environment, presets, ArtifactDownloads::unpack, loader(), Clock.systemUTC());
    }

    /**
     * Creates the store with its collaborators.
     *
     * @param hub the public hub
     * @param sourceHubs opens the hub of a configured source
     * @param sources the sources an administrator configured
     * @param environment environment lookup
     * @param presets finds preset servers
     * @param unpacking unpacks an archive to import
     * @param loader loads the list of the hub in the background
     * @param clock current time
     */
    McpMarket(McpHub hub, Function<McpSources.Source, McpHub> sourceHubs, SourceConfigs sources,
            Function<String, String> environment, Function<E2ARequestContext, List<Map<String, Object>>> presets,
            McpInstaller.Unpacking unpacking, Executor loader, Clock clock) {
        this.hub = hub;
        this.sourceHubs = sourceHubs;
        this.sources = sources;
        this.environment = environment;
        this.presets = presets;
        this.unpacking = unpacking;
        this.clock = clock;
        this.catalog = new McpHubCatalog(hub, loader, clock);
    }

    /**
     * One load at a time is enough. The thread ends when it is idle and never keeps the process alive.
     *
     * @return executor with one daemon thread that loads the list of the hub
     */
    private static Executor loader() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, IDLE_SECONDS, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), task -> {
                    Thread thread = new Thread(task, "mcp-hub-catalog");
                    thread.setDaemon(true);
                    // The text is left out: it can contain an address with a credential.
                    thread.setUncaughtExceptionHandler((failed, error) -> log.error(
                            "Load of the hub list broke off, thread={} error={}", failed.getName(),
                            error.getClass().getName()));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    /**
     * Answers {@code mcp.list}, {@code mcp.install}, {@code mcp.import_local} and {@code mcp.sources.providers}, and
     * {@code mcp.show} for everything that is no custom server.
     *
     * @param request the request
     * @param paths directories of the user
     * @param custom cards of the custom servers by name, in the form {@code mcp.list} answers
     * @return the answer
     */
    HandlerResult answer(E2ARequestContext request, ExtensionPaths paths, Map<String, Map<String, Object>> custom) {
        String method = String.valueOf(request.method());
        try {
            return switch (method) {
                case "mcp.list" -> list(request, paths, custom);
                case SHOW -> show(request, paths);
                case INSTALL -> install(request, paths);
                case "mcp.import_local" -> importLocal(request, paths);
                case "mcp.sources.providers" -> HandlerResult.ok(fields("type", "list", "providers",
                        isTenant(paths) ? sourcesOf(request).descriptions() : List.of()));
                default -> throw new IllegalArgumentException("No method of the store: " + method);
            };
        } catch (HubFailure e) {
            log.warn("Connector store request failed, method={} code={} status={}", method, e.code(), e.status());
            return failure(method, McpRequestException.INTERNAL, e.getMessage(), "internal_error");
        } catch (McpStorageException e) {
            log.warn("Connector store request failed, method={} reason={} cause={}", method, e.getMessage(),
                    e.getCause() == null ? "none" : e.getCause().getClass().getSimpleName());
            return failure(method, McpRequestException.INTERNAL, e.getMessage(), "internal_error");
        } catch (McpRequestException e) {
            return failure(method, e.code(), e.getMessage(), "bad_request");
        }
    }

    private static HandlerResult failure(String method, String code, String message, String type) {
        return HandlerResult.fail(code, message, Map.of("type", INSTALL.equals(method) ? "install_failed" : type));
    }

    /**
     * Finds an installed package by its id or by the asset it was installed from, which is what the WebUI sends to
     * uninstall it.
     *
     * @param paths directories of the user
     * @param idOrAsset package id or asset id
     * @param sourceId source of the asset, empty for any
     * @return the package
     */
    static Optional<McpPackage> find(ExtensionPaths paths, String idOrAsset, String sourceId) {
        return new McpShelf(paths, variable -> null, Clock.systemUTC()).find(idOrAsset, sourceId);
    }

    /**
     * Tells whether a name belongs to a server an administrator preset for the instance of a request. The user can
     * neither register nor remove it, and {@code mcp.show} describes it before a connector of the user with the same
     * name, unless the request names the source of the latter.
     *
     * @param request the request
     * @param name server name
     * @return true when the request means the preset server; false in the personal edition
     */
    boolean isPreset(E2ARequestContext request, String name) {
        boolean isOwnShown = SHOW.equals(request.method())
                && OWN_SOURCES.contains(text(request, "source").toLowerCase(Locale.ROOT));
        return request.tenantIdentity() != null && !isOwnShown && presetCards(request).containsKey(name);
    }

    /**
     * Removes the files and the installation record of a package. Its connection has ended before.
     *
     * @param paths directories of the user
     * @param item the package
     * @throws McpRequestException when it must not be removed
     */
    void remove(ExtensionPaths paths, McpPackage item) {
        new McpInstaller(paths.mcpDirectory(), clock).remove(item);
    }

    /**
     * Completes the answer of an installation by the first connect. An installed package stays installed when it cannot
     * be connected.
     *
     * @param installed answer of {@code mcp.install}
     * @param connect connects the package of a name and answers as {@code mcp.connect} does
     * @return the answer with {@code connect}; that of a failed installation as it is
     */
    static HandlerResult withConnect(HandlerResult installed, Function<String, HandlerResult> connect) {
        if (!installed.isSuccess() || !(installed.getResult().get("item") instanceof Map<?, ?> item)) {
            return installed;
        }
        String name = McpServerDefinition.text(item.get("name"));
        HandlerResult outcome;
        try {
            outcome = connect.apply(name);
        } catch (McpRequestException e) {
            outcome = e.toResult();
        }
        Map<String, Object> connected = new LinkedHashMap<>();
        if (outcome.isSuccess()) {
            connected.putAll(outcome.getResult());
        } else {
            connected.putAll(outcome.getDetails());
            connected.put("type", CONNECT_FAILED);
            connected.put("error", outcome.getMessage());
            connected.put("code", outcome.getCode());
            connected.put("name", name);
        }
        Map<String, Object> result = new LinkedHashMap<>(installed.getResult());
        result.put("connect", connected);
        return HandlerResult.ok(result);
    }

    /**
     * Completes the detail of a connected package by its tools.
     *
     * @param shown answer of {@code mcp.show}
     * @param tools finds the tools of the package of a name
     * @return the answer with the tools; that of another connector as it is
     */
    static HandlerResult withTools(HandlerResult shown, Function<String, List<McpToolInfo>> tools) {
        if (!shown.isSuccess() || !(shown.getResult().get("item") instanceof Map<?, ?> item)
                || !McpStateStore.CONNECTED.equals(item.get("connection_state"))
                || McpPackageCards.ENTERPRISE.equals(item.get("source"))) {
            return shown;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        item.forEach((key, value) -> detail.put(String.valueOf(key), value));
        detail.put("tools", tools.apply(McpServerDefinition.text(item.get("name"))).stream()
                .map(tool -> Map.of("name", tool.name(), "description", tool.description())).toList());
        return HandlerResult.ok(fields("type", "detail", "item", detail));
    }

    private HandlerResult list(E2ARequestContext request, ExtensionPaths paths,
            Map<String, Map<String, Object>> custom) {
        Map<String, Object> params = request.params();
        McpListQuery query = McpListQuery.of(params);
        McpShelf shelf = new McpShelf(paths, environment, clock);
        if (McpCards.isMine(params)) {
            List<Map<String, Object>> cards = shelf.mine(custom);
            return HandlerResult.ok(query.answer(isTenant(paths) ? withPresets(cards, presetCards(request)) : cards));
        }
        return HandlerResult.ok(isTenant(paths) ? sourceList(request, query, shelf) : hubList(params, query, shelf));
    }

    /**
     * The store of the personal edition: packages first, then what the hub has besides.
     *
     * @param params parameters of the request, for the use and the refresh of the cache
     * @param query search text, filters and page the user asked for
     * @param shelf installed packages of the user
     * @return the page of cards, whether the hub was unavailable or its list cut, and the state of a cached list
     */
    private Map<String, Object> hubList(Map<String, Object> params, McpListQuery query, McpShelf shelf) {
        Map<String, Map<String, Object>> cards = new LinkedHashMap<>();
        Set<String> installed = new HashSet<>();
        shelf.all().stream().filter(item -> !McpPackage.ORIGIN_LOCAL.equals(item.origin())).forEach(item -> {
            cards.put(item.id(), shelf.card(item));
            shelf.entry(item).ifPresent(entry -> installed.add(entry.assetId()));
        });
        List<McpHubAsset> assets = List.of();
        Map<String, Object> cache = null;
        boolean isDegraded = false;
        boolean isTruncated = false;
        if ("prefer_cache".equals(params.get("cache_mode")) && query.query().isEmpty()) {
            McpHubCatalog.Cached cached = catalog.cached(Boolean.TRUE.equals(params.get("refresh")));
            assets = cached.assets();
            cache = cached.state();
        } else {
            try {
                McpHubCatalog.Listing listing = catalog.search(query.query());
                assets = listing.assets();
                isTruncated = listing.isTruncated();
            } catch (HubFailure e) {
                log.warn("Hub not available, only installed connectors are listed, code={} status={}", e.code(),
                        e.status());
                isDegraded = true;
            }
        }
        for (McpHubAsset asset : assets) {
            Map<String, Object> present = cards.get(asset.name());
            if (present == null) {
                if (!installed.contains(asset.id())) {
                    cards.put(asset.name(), McpPackageCards.card(asset, ""));
                }
            } else {
                if (asset.id().equals(present.get("id")) && Boolean.TRUE.equals(present.get("installed"))) {
                    McpPackageCards.putPopularity(present, asset);
                }
            }
        }
        List<Map<String, Object>> sorted = new ArrayList<>(cards.values());
        sorted.sort(McpShelf.order());
        Map<String, Object> result = query.answer(sorted);
        result.put("degraded", isDegraded);
        result.put("truncated", isTruncated);
        if (cache != null) {
            result.put("cache", cache);
        }
        return result;
    }

    /**
     * The store of a tenant: one source, always read from there, marked with what is installed from it.
     *
     * @param request the request, which names the source
     * @param query search text, filters and page the user asked for
     * @param shelf installed packages of the user
     * @return the page of cards and whether the list of the source was cut
     */
    private Map<String, Object> sourceList(E2ARequestContext request, McpListQuery query, McpShelf shelf) {
        if (!STORE_FILTERS.contains(text(request, "filter").toLowerCase(Locale.ROOT))) {
            throw McpRequestException.badRequest("filter must be hub or local");
        }
        String sourceId = requireSourceId(request);
        McpHubCatalog.Listing listing = catalogOf(sourceOf(request, sourceId, McpSources.SEARCH)).search(query.query());
        Map<String, McpPackage> installed = new LinkedHashMap<>();
        shelf.all().forEach(item -> shelf.entry(item).filter(entry -> entry.sourceId().equals(sourceId))
                .ifPresent(entry -> installed.put(entry.assetId(), item)));
        List<Map<String, Object>> cards = new ArrayList<>();
        for (McpHubAsset asset : listing.assets()) {
            Map<String, Object> card = McpPackageCards.card(asset, sourceId);
            McpPackage item = installed.get(asset.id());
            if (item != null) {
                putInstalled(card, shelf.card(item), asset.version());
            }
            cards.add(card);
        }
        Map<String, Object> result = query.answer(cards);
        result.put("truncated", listing.isTruncated());
        return result;
    }

    private static void putInstalled(Map<String, Object> card, Map<String, Object> own, String offeredVersion) {
        for (String key : INSTALLED_FIELDS) {
            if (own.get(key) != null && !"".equals(own.get(key))) {
                card.put(key, own.get(key));
            }
        }
        card.put("has_update", !offeredVersion.isEmpty() && !offeredVersion.equals(own.get("installedVersion")));
    }

    /**
     * Adds the preset servers. A turn selects by name, so a connector of the user with the name of a preset one cannot
     * be used; it stays in the list, marked and with an id of its own, so that the user can remove it.
     *
     * @param cards cards of the user's own connectors
     * @param presets cards of the preset servers by name
     * @return the user's cards, marked where the name is taken, followed by the preset ones
     */
    private static List<Map<String, Object>> withPresets(List<Map<String, Object>> cards,
            Map<String, Map<String, Object>> presets) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> card : cards) {
            String name = String.valueOf(card.get("name"));
            if (presets.containsKey(name)) {
                Map<String, Object> marked = new LinkedHashMap<>(card);
                marked.put("conflict_with_preset", true);
                if (name.equals(card.get("id"))) {
                    marked.put("id", "local__" + name);
                }
                result.add(marked);
            } else {
                result.add(card);
            }
        }
        result.addAll(presets.values());
        return result;
    }

    private Map<String, Map<String, Object>> presetCards(E2ARequestContext request) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> server : presets.apply(request)) {
            String name = McpServerDefinition.text(server.get("name"));
            if (!name.isEmpty() && !Boolean.FALSE.equals(server.get("enabled"))) {
                result.putIfAbsent(name, McpPackageCards.preset(server));
            }
        }
        return result;
    }

    private HandlerResult show(E2ARequestContext request, ExtensionPaths paths) {
        String id = McpNames.require(text(request, "id").isEmpty() ? text(request, "name") : text(request, "id"),
                ID_REQUIRED);
        String sourceId = text(request, "source_id");
        Map<String, Object> item = isPreset(request, id) ? presetCards(request).get(id) : null;
        if (item == null) {
            McpShelf shelf = new McpShelf(paths, environment, clock);
            item = shelf.find(id, isTenant(paths) ? sourceId : "").map(shelf::detail).orElse(null);
        }
        if (item == null) {
            item = isTenant(paths)
                    ? McpPackageCards.detail(catalogOf(sourceOf(request, requireSourceId(request),
                            McpSources.GET_DETAIL)).find(id), sourceId)
                    : McpPackageCards.detail(catalog.find(id), "");
        }
        return HandlerResult.ok(fields("type", "detail", "item", item));
    }

    private HandlerResult install(E2ARequestContext request, ExtensionPaths paths) {
        String id = text(request, "id");
        if (id.isEmpty()) {
            throw McpRequestException.badRequest("Hub MCP asset id is required");
        }
        String sourceId = isTenant(paths) ? text(request, "source_id") : McpInstallLedger.DEFAULT_SOURCE;
        McpShelf shelf = new McpShelf(paths, environment, clock);
        Optional<McpInstallLedger.Entry> present = shelf.find(id, sourceId).flatMap(shelf::entry)
                .filter(entry -> entry.assetId().equals(id));
        if (present.isPresent()) {
            return installed(id, present.get().packageId(), present.get().sourceId());
        }
        McpInstaller installer = new McpInstaller(paths.mcpDirectory(), clock);
        String name;
        if (isTenant(paths)) {
            requireSourceId(request);
            if (text(request, "version_id").isEmpty()) {
                throw McpRequestException.badRequest("version_id is required");
            }
            McpSources.Source source = sourceOf(request, sourceId, McpSources.GET_ARTIFACT);
            name = new McpDownloads(sourceHubs.apply(source), installer, clock).fromSource(id, sourceId,
                    text(request, "version_id"), text(request, "package_name"), presetCards(request).keySet());
        } else {
            name = new McpDownloads(hub, installer, clock).fromHub(id);
        }
        log.info("Connector installed, package={}", name);
        return installed(id, name, sourceId);
    }

    private static HandlerResult installed(String id, String name, String sourceId) {
        Map<String, Object> item = fields("id", id, "name", name);
        item.put("installed", true);
        item.put("source", McpPackage.ORIGIN_HUB);
        item.put("source_id", sourceId);
        return HandlerResult.ok(fields("type", "installed", "item", item));
    }

    /**
     * Imports a package from this machine. A tenant must not: the path is one of the server, so the answer would tell
     * what is there and an import would publish it.
     *
     * @param request the request, whose {@code path} names the package
     * @param paths directories of the user
     * @return the answer with the id of the imported package
     */
    private HandlerResult importLocal(E2ARequestContext request, ExtensionPaths paths) {
        if (isTenant(paths)) {
            throw McpRequestException.badRequest("mcp.import_local is not available in the enterprise edition");
        }
        String given = text(request, "path");
        if (given.isEmpty()) {
            throw McpRequestException.badRequest("path is required");
        }
        String id = new McpInstaller(paths.mcpDirectory(), clock).importFrom(given, unpacking);
        log.info("Connector imported, package={}", id);
        Map<String, Object> result = fields("type", "imported", "id", id);
        result.put("package_name", id);
        return HandlerResult.ok(result);
    }

    private static String requireSourceId(E2ARequestContext request) {
        String sourceId = text(request, "source_id");
        if (sourceId.isEmpty()) {
            throw McpRequestException.badRequest("source_id is required");
        }
        return sourceId;
    }

    private McpSources.Source sourceOf(E2ARequestContext request, String sourceId, String capability) {
        return sourcesOf(request).find(sourceId, capability).orElseThrow(() -> McpRequestException.badRequest(
                "connector source is not registered: " + sourceId));
    }

    private McpSources sourcesOf(E2ARequestContext request) {
        return new McpSources(sources.of(request), hub.baseUrl(), environment);
    }

    private McpHubCatalog catalogOf(McpSources.Source source) {
        return new McpHubCatalog(sourceHubs.apply(source), Runnable::run, clock);
    }

    private static boolean isTenant(ExtensionPaths paths) {
        // Only the exact scope of the personal edition gets its rights.
        return !"".equals(paths.scope());
    }

    private static String text(E2ARequestContext request, String key) {
        return McpServerDefinition.text(request.params().get(key));
    }

    private static Map<String, Object> fields(String firstKey, Object firstValue, String secondKey,
            Object secondValue) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(firstKey, firstValue);
        result.put(secondKey, secondValue);
        return result;
    }
}
