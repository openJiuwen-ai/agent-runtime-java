/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import com.openjiuwen.service.adapters.agentcore.harness.hub.ArtifactDownloads;
import com.openjiuwen.service.adapters.agentcore.harness.hub.HubFailure;
import com.openjiuwen.service.adapters.agentcore.harness.skill.SkillPackageException;
import com.openjiuwen.service.e2a.bridge.E2ARequestContext;
import com.openjiuwen.service.e2a.bridge.HandlerResult;
import com.openjiuwen.service.e2a.wire.E2AConstants;
import com.openjiuwen.service.server.skill.SkillMessages;
import com.openjiuwen.service.server.skill.SkillMethods;
import com.openjiuwen.service.server.skill.SkillStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Answers the search over several skill markets and the RPCs of ClawHub and SkillNet.
 *
 * @since 2026-12-28
 */
public final class OnlineSkillMethods implements SkillMethods, AutoCloseable {
    private static final Set<String> METHODS = Set.of("skills.online_search.search",
            "skills.online_search.install",
            "skills.clawhub.get_token",
            "skills.clawhub.set_token",
            "skills.clawhub.search",
            "skills.clawhub.download",
            "skills.skillnet.search",
            "skills.skillnet.install",
            "skills.skillnet.install_status");
    private static final Logger log = LoggerFactory.getLogger(OnlineSkillMethods.class);
    private static final Duration SOURCE_TIMEOUT = Duration.ofSeconds(30);
    private static final int SEARCH_THREADS = 16;
    private static final int MAX_WAITING_SEARCHES = 64;
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 50;
    private static final int MAX_DETAIL = 500;
    private static final String SUCCESS = "success";
    private static final String SOURCE = "source";
    private static final String STATUS = "status";
    private static final String DETAIL = "detail";
    private static final String DETAIL_KEY = "detail_key";
    private static final String LIMIT = "limit";
    private static final String FORCE = "force";
    private static final String DISPLAY_NAME = "display_name";
    private static final String OWNER_HANDLE = "owner_handle";

    private final SkillMethods hub;
    private final ClawHubMarket clawHub;
    private final SkillNetMarket skillNet;
    private final Duration sourceTimeout;
    private final ThreadPoolExecutor searches;

    /**
     * Creates the group.
     *
     * @param hub the market of SwarmSkills Hub, one of the sources of the search
     * @param downloads downloads packages
     * @param environment environment lookup
     */
    public OnlineSkillMethods(HubSkillMethods hub, ArtifactDownloads downloads,
            Function<String, String> environment) {
        this(hub, OnlineTransport.of(downloads), environment, SOURCE_TIMEOUT);
    }

    /**
     * Creates the group from its parts.
     *
     * @param hub answers the RPCs of SwarmSkills Hub
     * @param transport sends the requests to the other markets
     * @param environment environment lookup
     * @param sourceTimeout time each market has for its part of a search
     */
    OnlineSkillMethods(SkillMethods hub, OnlineTransport transport,
            Function<String, String> environment, Duration sourceTimeout) {
        this.hub = hub;
        this.clawHub = new ClawHubMarket(transport);
        this.skillNet = new SkillNetMarket(transport, environment);
        this.sourceTimeout = sourceTimeout;
        this.searches = new ThreadPoolExecutor(SEARCH_THREADS, SEARCH_THREADS, 1, TimeUnit.MINUTES,
                new LinkedBlockingQueue<>(MAX_WAITING_SEARCHES), runnable -> {
                    Thread thread = new Thread(runnable, "skill-market-search");
                    thread.setDaemon(true);
                    // The text is left out: it may quote an address or a credential.
                    thread.setUncaughtExceptionHandler((failed, error) -> log.error(
                            "A search in a skill market broke off, error={}", error.getClass().getName()));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        searches.allowCoreThreadTimeOut(true);
    }

    @Override
    public Set<String> methods() {
        return METHODS;
    }

    @Override
    public HandlerResult answer(E2ARequestContext request, SkillStore store) throws IOException {
        Map<String, Object> params = request.params();
        // The search order of the store is: shipped, managed, copied by hand.
        Path directory = store.searchDirectories().get(1).toAbsolutePath().normalize();
        return switch (request.method()) {
            case "skills.online_search.search" -> HandlerResult.ok(search(request, store, directory));
            case "skills.online_search.install" -> install(request, store, directory);
            case "skills.clawhub.get_token" -> HandlerResult.ok(token(ClawHubToken.read(directory), true));
            case "skills.clawhub.set_token" -> HandlerResult.ok(setToken(params, store, directory));
            case "skills.clawhub.search" -> HandlerResult.ok(clawHub.search(params, ClawHubToken.read(directory)));
            case "skills.clawhub.download" -> HandlerResult.ok(clawHub.install(params, ClawHubToken.read(directory),
                    store, directory));
            case "skills.skillnet.search" -> HandlerResult.ok(skillNet.search(params));
            case "skills.skillnet.install" -> HandlerResult.ok(skillNet.install(params, store, directory,
                    request.tenantIdentity() != null));
            case "skills.skillnet.install_status" -> HandlerResult.ok(skillNet.status(params, directory));
            default -> HandlerResult.fail(E2AConstants.CODE_METHOD_NOT_FOUND,
                    "Method is not implemented: " + request.method());
        };
    }

    private static Map<String, Object> token(String token, boolean isStateWanted) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, true);
        result.put("token", ClawHubToken.mask(token));
        if (isStateWanted) {
            result.put("has_token", !token.isEmpty());
        }
        return result;
    }

    private static Map<String, Object> setToken(Map<String, Object> params, SkillStore store, Path directory)
            throws IOException {
        String token = OnlineParams.text(params, "token");
        ClawHubToken.write(store, directory, token);
        return token(token, false);
    }

    private Map<String, Object> search(E2ARequestContext request, SkillStore store, Path directory)
            throws IOException {
        Map<String, Object> params = request.params();
        String query = OnlineParams.text(params, params.get("query") != null ? "query" : "q");
        if (query.isEmpty()) {
            return refusedSearch("缺少参数: query");
        }
        OptionalLong requested = params.containsKey(LIMIT) ? OnlineParams.integer(params.get(LIMIT))
                : OptionalLong.of(DEFAULT_LIMIT);
        if (requested.isEmpty()) {
            return refusedSearch("参数 limit 必须是整数");
        }
        int limit = (int) Math.min(Math.max(requested.getAsLong(), 1), MAX_LIMIT);

        Map<String, Future<Map<String, Object>>> calls = new LinkedHashMap<>();
        List<Map<String, Object>> sources = new ArrayList<>();
        Map<String, Object> hubParams = new LinkedHashMap<>();
        hubParams.put("q", query);
        hubParams.put(LIMIT, limit);
        hubParams.put("cache_mode", params.get("cache_mode"));
        hubParams.put("refresh", params.getOrDefault("refresh", false));
        calls.put(OnlineSearchResults.TEAM_HUB, start(() -> payload(hub.answer(
                withMethod(request, "skills.teamskillshub.search", hubParams), store))));
        String token = ClawHubToken.read(directory);
        if (token.isEmpty()) {
            Map<String, Object> skipped = status(ClawHubMarket.SOURCE, "skipped", 0);
            skipped.put(DETAIL_KEY, ClawHubMarket.TOKEN_MISSING);
            sources.add(skipped);
        } else {
            calls.put(ClawHubMarket.SOURCE, start(() -> clawHub.search(Map.of("q", query, LIMIT, limit), token)));
        }
        return collect(query, limit, calls, sources);
    }

    private Future<Map<String, Object>> start(Callable<Map<String, Object>> call) {
        try {
            return searches.submit(call);
        } catch (RejectedExecutionException error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    private Map<String, Object> collect(String query, int limit, Map<String, Future<Map<String, Object>>> calls,
            List<Map<String, Object>> sources) throws IOException {
        long deadline = System.nanoTime() + sourceTimeout.toNanos();
        Map<String, List<?>> found = new LinkedHashMap<>();
        Object cache = null;
        for (Map.Entry<String, Future<Map<String, Object>>> call : calls.entrySet()) {
            Map<String, Object> payload = await(call.getValue(), deadline, calls);
            if (OnlineSearchResults.TEAM_HUB.equals(call.getKey())) {
                cache = payload.get("cache");
            }
            if (Boolean.TRUE.equals(payload.get(SUCCESS))) {
                List<?> skills = payload.get("skills") instanceof List<?> list
                        ? list.stream().filter(Map.class::isInstance).toList() : List.of();
                found.put(call.getKey(), skills);
                sources.add(status(call.getKey(), "success", skills.size()));
            } else {
                Map<String, Object> failed = status(call.getKey(), "error", 0);
                String detail = OnlineParams.text(payload, DETAIL);
                failed.put(DETAIL, detail.substring(0, Math.min(detail.length(), MAX_DETAIL)));
                failed.put(DETAIL_KEY, payload.get(DETAIL_KEY));
                sources.add(failed);
            }
        }
        sources.sort(Comparator.comparing(entry -> OnlineSearchResults.ORDER.indexOf(entry.get(SOURCE))));
        boolean isAnyFound = !found.isEmpty();
        boolean isAnyFailed = sources.stream().anyMatch(entry -> "error".equals(entry.get(STATUS)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, isAnyFound || !isAnyFailed);
        result.put("partial", isAnyFound && isAnyFailed);
        result.put("query", query);
        result.put("items", OnlineSearchResults.merge(query, found, limit));
        result.put("sources", sources);
        if (cache != null) {
            result.put("cache", cache);
        }
        return result;
    }

    /**
     * Waits for one market. Its failure becomes an answer, so that the other markets still count.
     *
     * @param call the running search in this market
     * @param deadline end of the waiting time on the clock of {@link System#nanoTime()}
     * @param all the searches in all markets, which are cancelled when this thread is interrupted
     * @return the answer of the market or a refusal that tells why there is none
     * @throws IOException when this thread is interrupted while it waits
     */
    private static Map<String, Object> await(Future<Map<String, Object>> call, long deadline,
            Map<String, Future<Map<String, Object>>> all) throws IOException {
        try {
            return call.get(Math.max(deadline - System.nanoTime(), 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            call.cancel(true);
            return OnlineParams.refusal("", "skills.onlineSearch.sourceTimeout");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            log.warn("A skill market could not be searched, error={}", cause.getClass().getName());
            // Only these messages are written for the user; others may quote an address or a file of the server.
            String detail = cause instanceof SkillPackageException refused ? SkillMessages.of(refused)
                    : cause instanceof HubFailure ? cause.getMessage() : "搜索失败，请稍后重试。";
            return OnlineParams.refusal(detail, null);
        } catch (InterruptedException error) {
            all.values().forEach(other -> other.cancel(true));
            // The exception ends the request, so nothing after it needs the interrupted status.
            throw new InterruptedIOException("The search was interrupted");
        }
    }

    private static Map<String, Object> payload(HandlerResult answer) {
        if (answer.isSuccess()) {
            return answer.getResult();
        }
        return OnlineParams.refusal(answer.getMessage(), answer.getDetails().get(DETAIL_KEY) instanceof String key
                ? key : null);
    }

    private static Map<String, Object> status(String source, String status, int count) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SOURCE, source);
        result.put(STATUS, status);
        result.put("count", count);
        return result;
    }

    private static Map<String, Object> refusedSearch(String detail) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(SUCCESS, false);
        result.put("partial", false);
        result.put("items", List.of());
        result.put("sources", List.of());
        result.put(DETAIL, detail);
        return result;
    }

    /**
     * Hands an installation to the market the card came from.
     *
     * @param request the request; its {@code source} names the market
     * @param store skills of the user
     * @param directory directory of the managed skills
     * @return the answer of the market, or a refusal when the market is unknown
     * @throws IOException when the market cannot read or write a file of the installation
     */
    private HandlerResult install(E2ARequestContext request, SkillStore store, Path directory) throws IOException {
        Map<String, Object> params = request.params();
        String given = OnlineParams.text(params, SOURCE);
        String source = given.isEmpty() ? OnlineSearchResults.TEAM_HUB : given.toLowerCase(Locale.ROOT);
        String identifier = params.get("identifier") != null ? OnlineParams.text(params, "identifier")
                : OnlineParams.text(params, "asset_id", "slug", "url");
        if (identifier.isEmpty()) {
            return HandlerResult.ok(OnlineParams.refusal("缺少参数: identifier", null));
        }
        Map<String, Object> forwarded = new LinkedHashMap<>();
        forwarded.put(FORCE, OnlineParams.isTrue(params.get(FORCE)));
        switch (source) {
            case OnlineSearchResults.TEAM_HUB, "swarmskillshub" -> {
                forwarded.put("asset_id", identifier);
                copy(params, forwarded, "version", "market_url", "plan_id", "confirmed", "expected_skill_type",
                        DISPLAY_NAME);
                return hub.answer(withMethod(request, "skills.teamskillshub.install", forwarded), store);
            }
            case ClawHubMarket.SOURCE -> {
                forwarded.put("slug", identifier);
                copy(params, forwarded, OWNER_HANDLE, DISPLAY_NAME, "version", "tag");
                return HandlerResult.ok(clawHub.install(forwarded, ClawHubToken.read(directory), store, directory));
            }
            case SkillNetMarket.SOURCE -> {
                String url = OnlineParams.text(params, "url");
                forwarded.put("url", url.isEmpty() ? identifier : url);
                copy(params, forwarded, "mirror_url");
                return HandlerResult.ok(skillNet.install(forwarded, store, directory,
                        request.tenantIdentity() != null));
            }
            default -> {
                return HandlerResult.ok(OnlineParams.refusal("不支持的 source: " + source,
                        "skills.onlineSearch.unsupportedSource"));
            }
        }
    }

    private static void copy(Map<String, Object> from, Map<String, Object> to, String... keys) {
        for (String key : keys) {
            if (from.get(key) != null) {
                to.put(key, from.get(key));
            }
        }
    }

    private static E2ARequestContext withMethod(E2ARequestContext request, String method,
            Map<String, Object> params) {
        return new E2ARequestContext(method, params, request.sessionId(), request.requestId(), request.userId(),
                request.channel(), request.isStream(), request.metadata(), request.tenantIdentity());
    }

    @Override
    public void close() {
        searches.shutdownNow();
        skillNet.close();
    }
}
