/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.web;

import com.openjiuwen.manager.web.infrastructure.HttpRelay;
import com.openjiuwen.manager.web.infrastructure.UrlQuoting;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of the module-level helpers of manager_server/manager_web.py (serve the Manager UI and
 * forward its API calls to Manager Server).
 *
 * <p>Pure helpers (path patterns, runtime-config injection, backend URL validation, cascade
 * matching, cache policy) are static. The team-reclaim cascade does I/O and runs on a bounded
 * background executor so the {@code /idp} response never waits for it.
 *
 * @since 2026-12-18
 */
@Component
public class ManagerWeb {
    /** {@code DELETE v1/orgs/{group_id}}. */
    public static final Pattern ORG_DELETE = Pattern.compile("^v1/orgs/([^/]+)/?$");

    /** {@code DELETE v1/orgs/{group_id}/members/{user_id}}. */
    public static final Pattern ORG_MEMBER_DELETE = Pattern.compile("^v1/orgs/([^/]+)/members/([^/]+)/?$");

    /** {@code DELETE v1/users/{user_id}}. */
    public static final Pattern USER_DELETE = Pattern.compile("^v1/users/([^/]+)/?$");

    /** {@code PUT v1/users/{user_id}/orgs}. */
    public static final Pattern USER_ORGS = Pattern.compile("^v1/users/([^/]+)/orgs/?$");

    /** Placeholder in the built index.html replaced at serve time. */
    public static final String WORKSPACE_QUOTA_PLACEHOLDER = "__WORKSPACE_QUOTA_ENABLED_VALUE__";

    /** Cache-Control of the index.html response ({@code _index_html_response}). */
    public static final String INDEX_CACHE_CONTROL = "no-cache, no-store, must-revalidate";

    /** Cache-Control forced on every text/html response by the {@code static_cache_control} middleware. */
    public static final String HTML_CACHE_CONTROL = "no-cache, must-revalidate";

    /** Default Cache-Control for hashed {@code /assets/} files. */
    public static final String ASSETS_CACHE_CONTROL = "public, max-age=31536000, immutable";

    /**
     * Default external dist directory, relative to the working directory: the Vite build output
     * of {@code manager-web/frontend} (Python: {@code applications/manager/manager_web/dist}).
     */
    public static final String DEFAULT_DIST = "../manager-web/frontend/dist";

    /** Timeout of each reclaim call ({@code httpx.AsyncClient(timeout=60.0)}). */
    public static final Duration RECLAIM_TIMEOUT = Duration.ofSeconds(60);

    private static final Logger LOG = LoggerFactory.getLogger(ManagerWeb.class);

    private static final int RECLAIM_THREADS = 8;

    private static final int RECLAIM_QUEUE_CAPACITY = 1024;

    private static final int REJECTED_BODY_LIMIT = 500;

    /**
     * Cascade tasks outlive the proxied identity response; keep a reference until done (Python
     * keeps them so the event loop cannot garbage-collect a running task; here the set lets
     * callers and tests observe in-flight cascades).
     */
    private final Set<CompletableFuture<Void>> reclaimTasks = ConcurrentHashMap.newKeySet();

    private final ThreadPoolExecutor reclaimExecutor;

    private final HttpClient reclaimClient;

    /**
     * Creates the helper with its bounded reclaim executor.
     */
    public ManagerWeb() {
        this.reclaimExecutor = new ThreadPoolExecutor(RECLAIM_THREADS, RECLAIM_THREADS, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(RECLAIM_QUEUE_CAPACITY), new ReclaimThreadFactory(),
                new ThreadPoolExecutor.AbortPolicy());
        this.reclaimExecutor.allowCoreThreadTimeOut(true);
        this.reclaimClient = HttpRelay.newClient(RECLAIM_TIMEOUT, false);
    }

    /**
     * Port of {@code _manager_web_dist()}: the default location of the built UI.
     *
     * @return the default dist directory (relative to the working directory)
     */
    public static String managerWebDist() {
        return DEFAULT_DIST;
    }

    /**
     * Port of {@code _inject_manager_web_runtime_config(document)}: injects deploy-time feature
     * flags into index.html (mirrors User Web).
     *
     * @param document index.html text
     * @param isWorkspaceQuotaEnabled value of {@code settings.workspace_quota_enabled}
     * @return the document with every placeholder replaced by {@code true}/{@code false}
     */
    public static String injectManagerWebRuntimeConfig(String document, boolean isWorkspaceQuotaEnabled) {
        return document.replace(WORKSPACE_QUOTA_PLACEHOLDER, isWorkspaceQuotaEnabled ? "true" : "false");
    }

    /**
     * Port of {@code _coerce_backend_url(raw)}.
     *
     * @param raw configured backend URL
     * @return the URL without surrounding whitespace and trailing slashes
     * @throws IllegalArgumentException when the URL is not http/https (Python {@code ValueError})
     */
    public static String coerceBackendUrl(String raw) {
        String url = raw.strip();
        int end = url.length();
        while (end > 0 && url.charAt(end - 1) == '/') {
            end--;
        }
        url = url.substring(0, end);
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw new IllegalArgumentException("backend url must be http/https: " + raw);
        }
        return url;
    }

    /**
     * Decides which reclaim cascade a successful {@code /idp} call triggers (the branch logic of
     * {@code relay_idp_api}).
     *
     * @param method HTTP method of the identity request
     * @param tail decoded path after {@code /idp/}
     * @return the identity to reclaim, or empty when the call does not change team ownership
     */
    public static Optional<ReclaimTarget> matchCascade(String method, String tail) {
        if ("DELETE".equals(method)) {
            Matcher matched = ORG_DELETE.matcher(tail);
            if (matched.matches()) {
                return Optional.of(ReclaimTarget.org(UrlQuoting.unquote(matched.group(1))));
            }
            matched = ORG_MEMBER_DELETE.matcher(tail);
            if (matched.matches()) {
                return Optional.of(ReclaimTarget.user(UrlQuoting.unquote(matched.group(2))));
            }
            matched = USER_DELETE.matcher(tail);
            if (matched.matches()) {
                return Optional.of(ReclaimTarget.user(UrlQuoting.unquote(matched.group(1))));
            }
            return Optional.empty();
        } else if ("PUT".equals(method)) {
            Matcher matched = USER_ORGS.matcher(tail);
            if (matched.matches()) {
                return Optional.of(ReclaimTarget.user(UrlQuoting.unquote(matched.group(1))));
            }
            return Optional.empty();
        } else {
            return Optional.empty();
        }
    }

    /**
     * Cache policy of the {@code static_cache_control} middleware: HTML may be cached but must be
     * revalidated (an unreleased refresh gets a 304); hashed {@code /assets/} are cached for a year.
     *
     * @param requestPath decoded request path
     * @param contentType response content type, empty when none
     * @param currentCacheControl Cache-Control already on the response, empty when none
     * @return the Cache-Control value the response must carry, or empty to leave it unset
     */
    public static Optional<String> cacheControlFor(String requestPath, Optional<String> contentType,
            Optional<String> currentCacheControl) {
        if (contentType.orElse("").toLowerCase(Locale.ROOT).contains("text/html")) {
            return Optional.of(HTML_CACHE_CONTROL);
        }
        if (requestPath.startsWith("/assets/")) {
            return Optional.of(currentCacheControl.orElse(ASSETS_CACHE_CONTROL));
        }
        return currentCacheControl;
    }

    /**
     * Port of {@code _spawn_reclaim(...)} for the cascade selected by {@link #matchCascade}.
     *
     * <p>Runs the cascade after the identity response, not on the {@code /idp} request path.
     * Each cluster keeps a 60 s budget inside Manager, so awaiting the cascade would make the
     * browser wait N*60 s on an operation that already succeeded, and a client timeout would
     * leave the remaining clusters unreclaimed.
     *
     * @param target identity to reclaim
     * @param backendUrl Manager Server base URL
     * @param authorization inbound {@code Authorization} header, empty when absent
     */
    public void spawnReclaim(ReclaimTarget target, String backendUrl, Optional<String> authorization) {
        Runnable job = () -> {
            if (target.kind() == ReclaimTarget.Kind.ORG) {
                reclaimOrgTeams(backendUrl, target.id(), authorization);
            } else {
                reclaimUserTeams(backendUrl, target.id(), authorization);
            }
        };
        CompletableFuture<Void> task;
        try {
            task = CompletableFuture.runAsync(job, reclaimExecutor);
        } catch (RejectedExecutionException exc) {
            LOG.error("team reclaim task failed: {}", exc.toString());
            return;
        }
        reclaimTasks.add(task);
        task.whenComplete((ignored, failure) -> reclaimDone(task, failure));
    }

    /**
     * Port of {@code _reclaim_org_teams}: after an organisation is deleted, asks Manager to stop
     * the live teams of that organisation and release their quota.
     *
     * @param backendUrl Manager Server base URL
     * @param groupId decoded organisation id
     * @param authorization inbound {@code Authorization} header, empty when absent
     */
    public void reclaimOrgTeams(String backendUrl, String groupId, Optional<String> authorization) {
        String url = backendUrl + "/api/v1/orgs/" + UrlQuoting.quote(groupId, "") + "/reclaim-teams";
        postReclaim(url, authorization, "org team reclaim");
    }

    /**
     * Port of {@code _reclaim_user_teams}: after a user is deleted or removed from an
     * organisation, asks Manager to stop the teams the user no longer belongs to.
     *
     * @param backendUrl Manager Server base URL
     * @param userId decoded user id
     * @param authorization inbound {@code Authorization} header, empty when absent
     */
    public void reclaimUserTeams(String backendUrl, String userId, Optional<String> authorization) {
        String url = backendUrl + "/api/v1/users/" + UrlQuoting.quote(userId, "") + "/reclaim-teams";
        postReclaim(url, authorization, "user team reclaim");
    }

    /**
     * Snapshot of the cascades still running ({@code _RECLAIM_TASKS}).
     *
     * @return in-flight reclaim tasks
     */
    public List<CompletableFuture<Void>> reclaimTasks() {
        return List.copyOf(reclaimTasks);
    }

    /**
     * Stops the reclaim executor; Python cancels pending tasks when the event loop stops.
     */
    @PreDestroy
    public void shutdown() {
        reclaimExecutor.shutdown();
        try {
            if (!reclaimExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                reclaimExecutor.shutdownNow();
            }
        } catch (InterruptedException exc) {
            reclaimExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void postReclaim(String url, Optional<String> authorization, String tag) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(RECLAIM_TIMEOUT)
                .POST(HttpRequest.BodyPublishers.noBody());
        authorization.filter(value -> !value.isEmpty()).ifPresent(value -> builder.header("Authorization", value));
        HttpResponse<byte[]> response;
        try {
            response = reclaimClient.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException exc) {
            LOG.error("{} failed: {}", tag, describe(exc));
            return;
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            LOG.error("{} failed: {}", tag, describe(exc));
            return;
        }
        reclaimResponse(response.statusCode(), response.body(), tag);
    }

    /**
     * Port of {@code _reclaim_response}: when Manager rejects the cascade, log the status code and
     * a body excerpt so the failure can be located.
     */
    private static void reclaimResponse(int statusCode, byte[] body, String tag) {
        if (statusCode >= 400) {
            String text = new String(body, StandardCharsets.UTF_8);
            if (text.length() > REJECTED_BODY_LIMIT) {
                text = text.substring(0, REJECTED_BODY_LIMIT);
            }
            LOG.error("{} rejected: status={} body={}", tag, statusCode, text);
        }
    }

    /**
     * Port of {@code _reclaim_done}: drops the task reference when the background cascade ends
     * and logs any unhandled failure.
     */
    private void reclaimDone(CompletableFuture<Void> task, Throwable failure) {
        reclaimTasks.remove(task);
        if (failure != null && !task.isCancelled()) {
            Throwable cause = failure.getCause() != null ? failure.getCause() : failure;
            LOG.error("team reclaim task failed: {}", cause.toString());
        }
    }

    private static String describe(Exception exc) {
        // Python logs str(exc): the message, which may be empty for some transport errors.
        return Optional.ofNullable(exc.getMessage()).orElse(exc.getClass().getSimpleName());
    }

    /**
     * Names reclaim threads {@code manager-web-reclaim-N} and logs uncaught failures.
     */
    private static final class ReclaimThreadFactory implements ThreadFactory {
        private final AtomicInteger counter = new AtomicInteger();

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "manager-web-reclaim-" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failed, exc) ->
                    LOG.error("team reclaim task failed: {}", exc.toString()));
            return thread;
        }
    }
}
