/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.routers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.managerconfigpush.Client;
import com.openjiuwen.manager.server.schemas.ResponseModel;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Port of manager_server/routers/org_cleanup_routers.py.
 *
 * <p>Team cascade cleanup after identity changes: deleting an organisation, deleting a user, or removing a user from
 * an organisation. Mounted in the admin subtree under {@code /api/v1} ({@code get_current_user} +
 * {@code require_admin}).
 *
 * @since 2026-12-18
 */
@RestController
@RequestMapping("/api/v1")
public class OrgCleanupRouters {
    private static final Logger LOG = LoggerFactory.getLogger(OrgCleanupRouters.class);

    private static final String INSTANCE_TABLE = "instance_info";

    private static final int CAP = 1000;

    private static final String PUBLIC_KEY_SUFFIX = "/v1/auth/public_key";

    /** Python {@code httpx.AsyncClient(timeout=10.0)}. */
    private static final Duration IDENTITY_TIMEOUT = Duration.ofSeconds(10);

    /** Per-cluster budget of the stop request (Python {@code timeout=60.0}). */
    private static final double FAN_OUT_TIMEOUT_SECONDS = 60.0;

    private static final int FAN_OUT_THREADS = 32;

    private static final String UNRESERVED =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-~";

    private final AuthGuards authGuards;

    private final DbHandler handler;

    private final Settings settings;

    private final Client client;

    private final ObjectMapper objectMapper;

    private final HttpClient identityHttp;

    private final ThreadPoolExecutor fanOutExecutor;

    /**
     * Creates the controller.
     *
     * @param authGuards authentication and admin guards
     * @param handler database handler (Python {@code get_db_handler})
     * @param settings application settings
     * @param client gateway config push client ({@code gateway_request})
     * @param objectMapper JSON mapper
     */
    public OrgCleanupRouters(AuthGuards authGuards, DbHandler handler, Settings settings, Client client,
            ObjectMapper objectMapper) {
        this.authGuards = authGuards;
        this.handler = handler;
        this.settings = settings;
        this.client = client;
        this.objectMapper = objectMapper;
        // trust_env=False: never route through environment proxies.
        this.identityHttp = HttpClient.newBuilder()
                .connectTimeout(IDENTITY_TIMEOUT)
                .proxy(HttpClient.Builder.NO_PROXY)
                .build();
        this.fanOutExecutor = new ThreadPoolExecutor(FAN_OUT_THREADS, FAN_OUT_THREADS, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(CAP * 4), namedThreads(), new ThreadPoolExecutor.CallerRunsPolicy());
        this.fanOutExecutor.allowCoreThreadTimeOut(true);
    }

    private static ThreadFactory namedThreads() {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, "team-reclaim-fanout-" + seq.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, e) -> LOG.error("uncaught error in {}", t.getName(), e));
            return thread;
        };
    }

    /**
     * Stops the fan-out executor.
     */
    @PreDestroy
    public void shutdown() {
        fanOutExecutor.shutdownNow();
    }

    /**
     * Admin guard ({@code Depends(require_admin)}).
     *
     * @param authorization {@code Authorization} header
     */
    @ModelAttribute
    public void requireAdmin(@RequestHeader(value = "Authorization", required = false) String authorization) {
        authGuards.requireAdmin(authGuards.requireManagerSurface(authGuards.getCurrentUser(authorization)));
    }

    /** Python {@code _identity_base_url}: derives the identity base URL from the public key URL. */
    private String identityBaseUrl() {
        String publicKey = rstripSlash(settings.identityPublicKeyUrl());
        if (publicKey.endsWith(PUBLIC_KEY_SUFFIX)) {
            return publicKey.substring(0, publicKey.length() - PUBLIC_KEY_SUFFIX.length());
        }
        return rstripSlash(settings.managerWebIdpTarget());
    }

    private static String rstripSlash(String value) {
        String text = value == null ? "" : value;
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    /**
     * Python {@code _user_org_groups}: the user's current organisations; {@code []} when the user no longer exists;
     * empty when the identity service is unavailable. Empty makes the caller abort the cascade, so "cannot read" is
     * never mistaken for "the user has no organisation" (which would wipe its quota).
     */
    private Optional<List<String>> userOrgGroups(String userId, String authorization) {
        String token = authorization == null ? "" : authorization.strip();
        String base = identityBaseUrl();
        if (token.isEmpty() || base.isEmpty()) {
            return Optional.empty();
        }
        HttpResponse<String> response;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/v1/users/" + quote(userId) + "/orgs"))
                    .timeout(IDENTITY_TIMEOUT)
                    .header("Authorization", token)
                    .GET()
                    .build();
            response = identityHttp.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException exc) {
            LOG.warn("read user orgs failed: {}", exc.toString());
            return Optional.empty();
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            LOG.warn("read user orgs failed: {}", exc.toString());
            return Optional.empty();
        }
        if (response.statusCode() == 404) {
            return Optional.of(List.of());
        }
        if (response.statusCode() != 200) {
            return Optional.empty();
        }
        JsonNode body;
        try {
            body = objectMapper.readTree(response.body());
        } catch (JsonProcessingException exc) {
            LOG.warn("read user orgs failed: invalid JSON");
            return Optional.empty();
        }
        JsonNode raw = body != null && body.isObject() ? body.get("group_ids") : null;
        if (raw == null || !raw.isArray()) {
            return Optional.empty();
        }
        List<String> groups = new ArrayList<>();
        for (JsonNode g : raw) {
            String text = pyStr(g).strip();
            if (!text.isEmpty()) {
                groups.add(text);
            }
        }
        return Optional.of(groups);
    }

    /** Python {@code str(value)} for a JSON array item. */
    private static String pyStr(JsonNode node) {
        if (node == null || node.isNull()) {
            return "None";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? "True" : "False";
        }
        if (node.isNumber()) {
            return node.numberValue().toString();
        }
        return node.toString();
    }

    /**
     * Python {@code _fan_out}: sends one stop request per cluster concurrently.
     *
     * <p>A single offline cluster must not serialise the others: each request keeps its own 60s budget and runs in
     * parallel. Every failure is logged, and the whole cascade reports 503 when no cluster accepted it, so a broken
     * deploy cannot look like a successful cleanup.
     */
    private List<Map<String, Object>> fanOut(String path, Map<String, Object> body) {
        List<String> clusterIds = new ArrayList<>();
        for (Map<String, Object> row : handler.listRecords(INSTANCE_TABLE, Map.of(), CAP, 0)) {
            Object raw = row.get("cluster_id");
            String cid = raw == null ? "" : String.valueOf(raw).strip();
            if (!cid.isEmpty()) {
                clusterIds.add(cid);
            }
        }
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (String cid : clusterIds) {
            futures.add(CompletableFuture.supplyAsync(() -> one(cid, path, body), fanOutExecutor));
        }
        List<Map<String, Object>> clusters = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> future : futures) {
            clusters.add(future.join());
        }
        boolean anyOk = clusters.stream().anyMatch(item -> Boolean.TRUE.equals(item.get("ok")));
        if (!clusters.isEmpty() && !anyOk) {
            LOG.error("team reclaim fan-out failed on every cluster: path={} clusters={}", path,
                    clusters.stream().map(item -> item.get("cluster_id")).toList());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "team reclaim failed on every cluster");
        }
        return clusters;
    }

    /** Sends one cleanup request to one cluster; a failure is recorded without interrupting the other clusters. */
    private Map<String, Object> one(String cid, String path, Map<String, Object> body) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("cluster_id", cid);
        try {
            client.gatewayRequest(cid, "POST", path, new LinkedHashMap<>(body), FAN_OUT_TIMEOUT_SECONDS);
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: any per-cluster failure becomes an ok=false entry.
            LOG.error("team reclaim fan-out failed: cluster={} path={} error={}", cid, path, exc.getMessage());
            result.put("ok", Boolean.FALSE);
            result.put("error", exc.getMessage() == null ? "" : exc.getMessage());
            return result;
        }
        result.put("ok", Boolean.TRUE);
        return result;
    }

    /** Python {@code urllib.parse.quote(value, safe='')} (UTF-8, unreserved characters kept). */
    static String quote(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if (c < 128 && UNRESERVED.indexOf(c) >= 0) {
                out.append(c);
            } else {
                out.append('%').append(String.format(java.util.Locale.ROOT, "%02X", b & 0xFF));
            }
        }
        return out.toString();
    }

    /**
     * {@code POST /api/v1/orgs/{group_id}/reclaim-teams}: stops the live teams of the organisation in every
     * cluster and releases their quota.
     *
     * @param groupId group id
     * @return group id and per-cluster results
     */
    @PostMapping("/orgs/{group_id}/reclaim-teams")
    public ResponseModel<Object> reclaimOrgTeams(@PathVariable("group_id") String groupId) {
        String gid = groupId.strip();
        if (gid.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "group_id is required");
        }
        List<Map<String, Object>> clusters = fanOut("/api/v1/team-quota/orgs/" + quote(gid) + "/stop", Map.of());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("group_id", gid);
        data.put("clusters", clusters);
        return new ResponseModel<>(200, "success", data);
    }

    /**
     * {@code POST /api/v1/users/{user_id}/reclaim-teams}: stops the teams of organisations the user no longer
     * belongs to. When the user was deleted the keep set is empty and all of its teams stop.
     *
     * @param userId user id
     * @param authorization {@code Authorization} header, forwarded to the identity service
     * @return user id, kept group ids and per-cluster results
     */
    @PostMapping("/users/{user_id}/reclaim-teams")
    public ResponseModel<Object> reclaimUserTeams(@PathVariable("user_id") String userId,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        String uid = userId.strip();
        if (uid.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "user_id is required");
        }
        List<String> keep = userOrgGroups(uid, authorization).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "identity directory unavailable"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keep_group_ids", keep);
        List<Map<String, Object>> clusters = fanOut("/api/v1/team-quota/users/" + quote(uid) + "/stop", body);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("user_id", uid);
        data.put("keep_group_ids", keep);
        data.put("clusters", clusters);
        return new ResponseModel<>(200, "success", data);
    }
}
