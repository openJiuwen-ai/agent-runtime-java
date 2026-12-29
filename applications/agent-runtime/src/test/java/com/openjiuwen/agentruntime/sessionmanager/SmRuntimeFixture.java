/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.openjiuwen.agentruntime.Config;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.LocalRedisServer;
import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.RMKeys;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.agentruntime.resourcemanager.ResourceOrchestrator;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.resourcemanager.ResourceSweeper;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Port of tests/conftest.py ({@code Runtime} harness, {@code split_sync_payload} helper and the fixtures
 * {@code runtime} / {@code routing_runtime} / {@code runtime_no_lua}).
 *
 * <p>Full component wiring: SM (orchestrator / sweeper / facade / config_store) + RM (orchestrator / sweeper /
 * facade) + {@link FakeK8sPodClient}, sharing one in-process Redis (jedis-mock) and one temp-file SQLite DB.
 *
 * @since 2026-12-18
 */
final class SmRuntimeFixture implements AutoCloseable {
    /** Scope seeded by {@link #seedTemplate}. */
    static final String SCOPE = "scope-main";

    final LocalRedisServer server;

    final LettuceConnectionFactory factory;

    final StringRedisTemplate redis;

    final SQLiteHandler db;

    final Path dbDir;

    final FakeK8sPodClient k8s;

    final SessionState smState;

    final ResourceState rmState;

    final SessionManagerFacade smFacade;

    final ResourceOrchestrator rmOrchestrator;

    final ResourceManagerFacade rmFacade;

    final ConfigStore configStore;

    final SessionOrchestrator orchestrator;

    final SessionSweeper smSweeper;

    final ResourceSweeper rmSweeper;

    final String deployMode;

    /** Pool parameter pushes ({@code (scope_id, pool, pod_spec)}) recorded for assertions. */
    final List<Object[]> poolPushes = new CopyOnWriteArrayList<>();

    /** Generation bumps recorded for assertions. */
    final List<String> genBumps = new CopyOnWriteArrayList<>();

    private SmRuntimeFixture(Boolean useLua, String deployMode) {
        this.deployMode = deployMode;
        this.server = LocalRedisServer.start();
        this.factory = server.connectionFactory();
        factory.afterPropertiesSet();
        factory.start();
        this.redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        try {
            this.dbDir = Files.createTempDirectory("sm-runtime-fixture");
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
        this.db = new SQLiteHandler(dbDir.resolve("test.db").toString());
        db.connect();
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_CONTAINER_TABLE_DEF);
        db.initTable(ConfigStoreModule.ROUTING_SCOPE_TABLE_DEF);
        this.k8s = new FakeK8sPodClient();
        this.smState = new SessionState(redis, new SMKeys(Config.smKeyPrefix("")), useLua);
        this.rmState = new ResourceState(redis, new RMKeys(Config.rmKeyPrefix("")), useLua);
        this.smFacade = new SessionManagerFacade(smState);
        this.rmOrchestrator = new ResourceOrchestrator(rmState, k8s,
            new ResourceOrchestrator.Options(null, new LinkMTLSConfig(LinkMTLSMode.OFF), deployMode, smFacade),
            Clock.systemUTC());
        this.rmFacade = new ResourceManagerFacade(rmOrchestrator);
        ConfigStore.Callbacks callbacks = new ConfigStore.Callbacks(
            (scopeId, pool, podSpec) -> {
                poolPushes.add(new Object[] {scopeId, pool, podSpec});
                rmFacade.updatePoolConfig(scopeId, pool, podSpec);
            },
            rmFacade::knownScopeIds,
            scopeId -> {
                genBumps.add(scopeId);
                return rmFacade.bumpGeneration(scopeId);
            },
            rmFacade::sunsetPendingPods,
            rmFacade::declaredPods,
            rmFacade::dropDeclared);
        this.configStore = new ConfigStore(db, smState, callbacks, Clock.systemUTC());
        this.orchestrator = newOrchestrator(smState, rmFacade);
        this.smSweeper = new SessionSweeper(smState, rmFacade, Clock.systemUTC());
        this.rmSweeper = new ResourceSweeper(rmState, k8s, smFacade, rmOrchestrator,
            ResourceSweeper.HEALTH_FAIL_THRESHOLD, null, deployMode, Clock.systemUTC());
    }

    /**
     * Fixture {@code runtime}: Lua mode, full deploy mode.
     *
     * @return the harness
     */
    static SmRuntimeFixture full() {
        return new SmRuntimeFixture(Boolean.TRUE, "full");
    }

    /**
     * Fixture {@code routing_runtime}: Lua mode, routing deploy mode.
     *
     * @return the harness
     */
    static SmRuntimeFixture routing() {
        return new SmRuntimeFixture(Boolean.TRUE, "routing");
    }

    /**
     * {@code Runtime(..., use_lua=..., deploy_mode=...)}.
     *
     * @param useLua Lua mode
     * @param deployMode deploy mode
     * @return the harness
     */
    static SmRuntimeFixture of(boolean useLua, String deployMode) {
        return new SmRuntimeFixture(useLua, deployMode);
    }

    /**
     * A session orchestrator over the given (possibly spied) collaborators, same options as the harness one.
     *
     * @param state SM state
     * @param rm RM facade
     * @return a new orchestrator
     */
    SessionOrchestrator newOrchestrator(SessionState state, ResourceManagerFacade rm) {
        return new SessionOrchestrator(state, configStore, rm,
            new SessionOrchestrator.Options(60, null, deployMode), Clock.systemUTC());
    }

    /**
     * Python {@code seed_template}: full push of one template plus one catch-all scope (empty routing_rules).
     *
     * @param overrides legacy inline template keys overriding the defaults
     */
    void seedTemplate(Map<String, Object> overrides) {
        seedTemplate("tpl-1", SCOPE, overrides);
    }

    /**
     * Python {@code seed_template(template_id, scope_id, **overrides)}.
     *
     * @param templateId template id
     * @param scopeId scope id
     * @param overrides legacy inline template keys overriding the defaults
     */
    void seedTemplate(String templateId, String scopeId, Map<String, Object> overrides) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("template_id", templateId);
        template.put("agent_image", "agentserver:1.0");
        template.put("namespace", "default");
        template.put("scope_concurrency", 3);
        template.put("pod_concurrency", 2);
        template.put("session_ttl", 60);
        template.put("pod_ttl", 300);
        template.put("min_idle_pods", 0);
        template.putAll(overrides);
        configStore.configSync(splitSyncPayload(List.of(template),
            List.of(scope(scopeId, 0, templateId, ""))));
    }

    /**
     * Python {@code runtime.route(session_id)} with the default group/bot/user and request id
     * {@code req-<session_id>}.
     *
     * @param sessionId session id
     * @return {pod_sse_url, pod_id}
     */
    Map<String, Object> route(String sessionId) {
        return route(sessionId, "grp", null);
    }

    /**
     * Python {@code runtime.route(session_id, group_id=..., request_id=...)}.
     *
     * @param sessionId session id
     * @param groupId group id
     * @param requestId request id, {@code null} for {@code req-<session_id>}
     * @return {pod_sse_url, pod_id}
     */
    Map<String, Object> route(String sessionId, String groupId, String requestId) {
        return orchestrator.route(requestId == null ? "req-" + sessionId : requestId, sessionId, groupId, "bot",
            "user");
    }

    /**
     * Scope wire entry.
     *
     * @param scopeId scope id
     * @param index priority index
     * @param templateId template id
     * @param rules routing rules expression
     * @return mutable scope dict
     */
    static Map<String, Object> scope(String scopeId, int index, String templateId, String rules) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("scope_id", scopeId);
        scope.put("index", index);
        scope.put("template_id", templateId);
        scope.put("routing_rules", rules);
        return scope;
    }

    /**
     * Python {@code split_sync_payload} for legacy templates without mounts or sidecars: converts the inline
     * template dicts into the three-part {@code {containers, templates, scopes}} payload. Main container id is
     * {@code c-<template_id>}.
     *
     * @param templates legacy template dicts
     * @param scopes scope dicts
     * @return config_sync payload
     */
    static Map<String, Object> splitSyncPayload(List<Map<String, Object>> templates,
        List<Map<String, Object>> scopes) {
        List<Map<String, Object>> containers = new ArrayList<>();
        List<Map<String, Object>> split = new ArrayList<>();
        List<String> templateKeys = List.of("template_id", "template_name", "description", "enabled", "data",
            "namespace", "pod_name", "sse_path", "kubeconfig", "ready_timeout", "ready_poll_interval",
            "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods");
        for (Map<String, Object> t : templates) {
            String tid = (String) t.get("template_id");
            Object ssePort = t.getOrDefault("sse_port", 8080);
            Object containerPort = t.getOrDefault("container_port", 8080);
            List<Map<String, Object>> ports = new ArrayList<>();
            ports.add(map("name", "sse", "containerPort", ssePort));
            if (!containerPort.equals(ssePort)) {
                ports.add(map("name", "http", "containerPort", containerPort));
            }
            Map<String, Object> probe = map(
                "httpGet", map("path", t.getOrDefault("health_path", "/health"), "port", ssePort),
                "initialDelaySeconds", t.getOrDefault("readiness_initial_delay", 5),
                "periodSeconds", t.getOrDefault("readiness_period", 5));
            Map<String, Object> main = map(
                "container_id", "c-" + tid,
                "name", t.getOrDefault("container_name", "agent"),
                "image", t.getOrDefault("agent_image", ""),
                "ports", ports,
                "readinessProbe", probe);
            containers.add(main);
            Map<String, Object> template = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : t.entrySet()) {
                if (templateKeys.contains(entry.getKey())) {
                    template.put(entry.getKey(), entry.getValue());
                }
            }
            template.put("main_container_id", "c-" + tid);
            split.add(template);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("containers", containers);
        payload.put("templates", split);
        payload.put("scopes", scopes);
        return payload;
    }

    /**
     * Small ordered map literal.
     *
     * @param keyValues alternating keys and values
     * @return mutable map
     */
    static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /**
     * Polls a condition (fire-and-forget idle_consider runs on an executor; Python yields the event loop).
     *
     * @param condition condition
     * @param timeoutMillis upper bound
     * @return whether the condition became true
     */
    static boolean await(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }

    @Override
    public void close() {
        smSweeper.close();
        configStore.close();
        db.disconnect();
        factory.destroy();
        server.close();
        try (var files = Files.walk(dbDir)) {
            files.sorted((a, b) -> b.compareTo(a)).forEach(path -> path.toFile().delete());
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
    }
}
