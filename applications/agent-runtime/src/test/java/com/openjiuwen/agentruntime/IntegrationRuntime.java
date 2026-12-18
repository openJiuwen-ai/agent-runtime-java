/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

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
import java.util.function.UnaryOperator;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.openjiuwen.agentruntime.evaluation.EvaluationCollector;
import com.openjiuwen.agentruntime.evaluation.EvaluationState;
import com.openjiuwen.agentruntime.evaluation.Evaluator;
import com.openjiuwen.agentruntime.evaluation.LLMClient;
import com.openjiuwen.agentruntime.evaluation.ScopeTelemetryBuffer;
import com.openjiuwen.agentruntime.resourcemanager.FakeK8sPodClient;
import com.openjiuwen.agentruntime.resourcemanager.RMKeys;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.agentruntime.resourcemanager.ResourceOrchestrator;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.resourcemanager.ResourceSweeper;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule;
import com.openjiuwen.agentruntime.sessionmanager.PeriodicRefresher;
import com.openjiuwen.agentruntime.sessionmanager.PoolConfigPush;
import com.openjiuwen.agentruntime.sessionmanager.SMKeys;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.agentruntime.sessionmanager.SessionOrchestrator;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.SessionSweeper;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.foundation.security.LinkMTLSMode;
import com.openjiuwen.runtime.service.ServiceConfig;

/**
 * Port of the {@code Runtime} harness of tests/conftest.py for the integration suites of the root package
 * (test_no_lua_mode, test_infra_faults, test_corner_cases, test_audit_repro, test_force_refresh).
 *
 * <p>Full component wiring: SM (orchestrator / sweeper / facade / config_store) + RM (orchestrator / sweeper /
 * facade) over one shared in-process Redis (jedis-mock) and one temp-file SQLite DB, with a pluggable pod client
 * (default {@link FakeK8sPodClient}). Pool pushes and generation bumps are recorded like the Python harness.
 *
 * @since 2026-12-18
 */
public final class IntegrationRuntime implements AutoCloseable {
    /** Scope seeded by {@link #seedTemplate}. */
    public static final String SCOPE = "scope-main";

    /** Template keys kept by {@code split_sync_payload} (everything else describes the main container). */
    private static final List<String> TEMPLATE_KEYS = List.of("template_id", "template_name", "description",
        "enabled", "data", "namespace", "pod_name", "sse_path", "kubeconfig", "ready_timeout",
        "ready_poll_interval", "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods");

    public final LocalRedisServer server;

    public final LettuceConnectionFactory factory;

    public final StringRedisTemplate redis;

    public final SQLiteHandler db;

    public final Path dbDir;

    public final FakeK8sPodClient k8s;

    public final SessionState smState;

    public final ResourceState rmState;

    public final SessionManagerFacade smFacade;

    public final ResourceOrchestrator rmOrchestrator;

    public final ResourceManagerFacade rmFacade;

    public final ConfigStore configStore;

    public final SessionOrchestrator orchestrator;

    public final SessionSweeper smSweeper;

    public final ResourceSweeper rmSweeper;

    public final String deployMode;

    /** Pool parameter pushes ({@code (scope_id, pool, pod_spec)}) recorded for assertions. */
    public final List<Object[]> poolPushes = new CopyOnWriteArrayList<>();

    /** Generation bumps recorded for assertions. */
    public final List<String> genBumps = new CopyOnWriteArrayList<>();

    /** Push hook of the config store; tests may swap it ({@code runtime.config_store._push = ...}). */
    private volatile PoolConfigPush push;

    private IntegrationRuntime(Boolean useLua, String deployMode, FakeK8sPodClient k8s) {
        this(useLua, deployMode, k8s, UnaryOperator.identity(), UnaryOperator.identity());
    }

    private IntegrationRuntime(Boolean useLua, String deployMode, FakeK8sPodClient k8s,
        UnaryOperator<SessionState> smDecorator, UnaryOperator<ResourceState> rmDecorator) {
        this.deployMode = deployMode;
        this.server = LocalRedisServer.start();
        this.factory = server.connectionFactory();
        factory.afterPropertiesSet();
        factory.start();
        this.redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        try {
            this.dbDir = Files.createTempDirectory("integration-runtime");
        } catch (IOException exc) {
            throw new UncheckedIOException(exc);
        }
        this.db = new SQLiteHandler(dbDir.resolve("test.db").toString());
        db.connect();
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_CONTAINER_TABLE_DEF);
        db.initTable(ConfigStoreModule.ROUTING_SCOPE_TABLE_DEF);
        this.k8s = k8s;
        this.smState = smDecorator.apply(new SessionState(redis, new SMKeys(Config.smKeyPrefix("")), useLua));
        this.rmState = rmDecorator.apply(new ResourceState(redis, new RMKeys(Config.rmKeyPrefix("")), useLua));
        this.smFacade = new SessionManagerFacade(smState);
        this.rmOrchestrator = new ResourceOrchestrator(rmState, k8s,
            new ResourceOrchestrator.Options(null, new LinkMTLSConfig(LinkMTLSMode.OFF), deployMode, smFacade),
            Clock.systemUTC());
        this.rmFacade = new ResourceManagerFacade(rmOrchestrator);
        this.push = (scopeId, pool, podSpec) -> {
            poolPushes.add(new Object[] {scopeId, pool, podSpec});
            rmFacade.updatePoolConfig(scopeId, pool, podSpec);
        };
        ConfigStore.Callbacks callbacks = new ConfigStore.Callbacks(
            (scopeId, pool, podSpec) -> push.push(scopeId, pool, podSpec),
            rmFacade::knownScopeIds,
            scopeId -> {
                genBumps.add(scopeId);
                return rmFacade.bumpGeneration(scopeId);
            },
            rmFacade::sunsetPendingPods,
            rmFacade::declaredPods,
            rmFacade::dropDeclared);
        this.configStore = new ConfigStore(db, smState, callbacks, Clock.systemUTC());
        this.orchestrator = newOrchestrator(rmFacade);
        this.smSweeper = new SessionSweeper(smState, rmFacade, Clock.systemUTC());
        this.rmSweeper = new ResourceSweeper(rmState, k8s, smFacade, rmOrchestrator,
            ResourceSweeper.HEALTH_FAIL_THRESHOLD, null, deployMode, Clock.systemUTC());
    }

    /**
     * Fixture {@code runtime}: Lua mode, full deploy mode, plain {@link FakeK8sPodClient}.
     *
     * @return the harness
     */
    public static IntegrationRuntime full() {
        return new IntegrationRuntime(Boolean.TRUE, "full", new FakeK8sPodClient());
    }

    /**
     * Fixture {@code runtime_no_lua}: WATCH/MULTI/EXEC state facades.
     *
     * @return the harness
     */
    public static IntegrationRuntime noLua() {
        return new IntegrationRuntime(Boolean.FALSE, "full", new FakeK8sPodClient());
    }

    /**
     * {@code Runtime(db, redis, k8s)} with a custom pod client.
     *
     * @param k8s pod client
     * @return the harness
     */
    public static IntegrationRuntime withK8s(FakeK8sPodClient k8s) {
        return new IntegrationRuntime(Boolean.TRUE, "full", k8s);
    }

    /**
     * Lua mode harness whose state facades are wrapped before wiring (Python tests that monkeypatch a state
     * method such as {@code runtime.rm_state.register_pod = flaky} use Mockito spies here).
     *
     * @param smDecorator wraps the SM state (e.g. {@code Mockito::spy})
     * @param rmDecorator wraps the RM state
     * @return the harness
     */
    public static IntegrationRuntime decorated(UnaryOperator<SessionState> smDecorator,
        UnaryOperator<ResourceState> rmDecorator) {
        return new IntegrationRuntime(Boolean.TRUE, "full", new FakeK8sPodClient(), smDecorator, rmDecorator);
    }

    /**
     * Current pool push hook ({@code runtime.config_store._push}).
     *
     * @return the hook
     */
    public PoolConfigPush push() {
        return push;
    }

    /**
     * Replaces the pool push hook ({@code runtime.config_store._push = ...}).
     *
     * @param hook new hook
     */
    public void setPush(PoolConfigPush hook) {
        this.push = hook;
    }

    /**
     * A session orchestrator over the given (possibly spied) RM facade, same options as the harness one.
     *
     * @param rm RM facade
     * @return a new orchestrator
     */
    public SessionOrchestrator newOrchestrator(ResourceManagerFacade rm) {
        return new SessionOrchestrator(smState, configStore, rm,
            new SessionOrchestrator.Options(60, null, deployMode), Clock.systemUTC());
    }

    /**
     * The SM system context over this harness (Python {@code OrchestratorSystemContext(redis_client=..., db=...,
     * k8s=..., settings=..., arc=AgentRuntimeConfig(mode="local"), instance_id=...)}).
     *
     * @param contextDb DB handler owned by the context (connected by its start)
     * @param instanceId instance id
     * @return the (not started) context
     */
    public OrchestratorSystemContext systemContext(SQLiteHandler contextDb, String instanceId) {
        Map<String, String> envMap = Map.of("AGENT_RUNTIME_MODE", "local");
        AgentRuntimeConfig arc = AgentRuntimeConfig.fromEnv(envMap::get);
        ServiceConfig settings = ServiceConfig.fromEnv(key -> null);
        LinkMTLSConfig linkMtls = new LinkMTLSConfig(LinkMTLSMode.OFF);
        Config keyConfig = new Config(key -> null);
        ConfigStore store = new ConfigStore(contextDb, smState, new ConfigStore.Callbacks(
            rmFacade::updatePoolConfig, rmFacade::knownScopeIds, rmFacade::bumpGeneration,
            rmFacade::sunsetPendingPods, rmFacade::declaredPods, rmFacade::dropDeclared), Clock.systemUTC());
        EvaluationState evalState = new EvaluationState(redis, keyConfig);
        ScopeTelemetryBuffer telemetry = new ScopeTelemetryBuffer();
        EvaluationCollector collector = new EvaluationCollector(evalState, smState, rmState);
        Evaluator evaluator = new Evaluator(collector, new LLMClient(), evalState, arc, instanceId);
        OrchestratorSystemContext.Resources resources = new OrchestratorSystemContext.Resources(redis, contextDb,
            k8s, settings, arc, linkMtls, keyConfig, new LinkBindingState(Clock.systemUTC()));
        OrchestratorSystemContext.Modules modules = new OrchestratorSystemContext.Modules(smFacade, rmFacade, store,
            new SessionSweeper(smState, rmFacade, Clock.systemUTC()),
            new PeriodicRefresher(store, smState, Clock.systemUTC()), rmSweeper, evalState, telemetry, collector,
            evaluator);
        return new OrchestratorSystemContext(resources, modules, instanceId, true);
    }

    /**
     * Python {@code seed_template(**overrides)}: one template plus one catch-all scope ({@link #SCOPE}).
     *
     * @param overrides legacy inline template keys overriding the defaults
     */
    public void seedTemplate(Map<String, Object> overrides) {
        seedTemplate("tpl-1", SCOPE, overrides);
    }

    /**
     * Python {@code seed_template(template_id, scope_id, **overrides)}.
     *
     * @param templateId template id
     * @param scopeId scope id
     * @param overrides legacy inline template keys overriding the defaults
     */
    public void seedTemplate(String templateId, String scopeId, Map<String, Object> overrides) {
        Map<String, Object> template = defaultTemplate(templateId);
        template.putAll(overrides);
        configStore.configSync(splitSyncPayload(List.of(template), List.of(scope(scopeId, 0, templateId, ""))));
    }

    /**
     * The default legacy template of {@code seed_template} / {@code _tpl}.
     *
     * @param templateId template id
     * @return mutable template dict
     */
    public static Map<String, Object> defaultTemplate(String templateId) {
        return map("template_id", templateId, "agent_image", "agentserver:1.0", "namespace", "default",
            "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", 60, "pod_ttl", 300, "min_idle_pods", 0);
    }

    /**
     * Python {@code runtime.route(session_id)} with the default group/bot/user and request id
     * {@code req-<session_id>}.
     *
     * @param sessionId session id
     * @return {pod_sse_url, pod_id}
     */
    public Map<String, Object> route(String sessionId) {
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
    public Map<String, Object> route(String sessionId, String groupId, String requestId) {
        return orchestrator.route(requestId == null ? "req-" + sessionId : requestId, sessionId, groupId, "bot",
            "user");
    }

    /**
     * Python {@code _natural_idle}: waits for the session to expire naturally, drives a real sweep tick and
     * waits for idle_consider to land the pod in the RM idle pool.
     *
     * @param ttlWaitMillis time to wait for the session to expire
     * @return the pod that turned idle
     */
    public String naturalIdle(long ttlWaitMillis) {
        sleep(ttlWaitMillis);
        smSweeper.sweepOnce();
        for (int i = 0; i < 100; i++) {
            List<String> idle = rmState.idlePods(SCOPE);
            if (!idle.isEmpty()) {
                return idle.get(0);
            }
            sleep(20);
        }
        throw new AssertionError("pod never transitioned to idle via real lifecycle");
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
    public static Map<String, Object> scope(String scopeId, int index, String templateId, String rules) {
        return map("scope_id", scopeId, "index", index, "template_id", templateId, "routing_rules", rules);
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
    public static Map<String, Object> splitSyncPayload(List<Map<String, Object>> templates,
        List<Map<String, Object>> scopes) {
        List<Map<String, Object>> containers = new ArrayList<>();
        List<Map<String, Object>> split = new ArrayList<>();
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
            containers.add(map(
                "container_id", "c-" + tid,
                "name", t.getOrDefault("container_name", "agent"),
                "image", t.getOrDefault("agent_image", ""),
                "ports", ports,
                "readinessProbe", probe));
            Map<String, Object> template = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : t.entrySet()) {
                if (TEMPLATE_KEYS.contains(entry.getKey())) {
                    template.put(entry.getKey(), entry.getValue());
                }
            }
            template.put("main_container_id", "c-" + tid);
            split.add(template);
        }
        return map("containers", containers, "templates", split, "scopes", scopes);
    }

    /**
     * Small ordered map literal (nulls allowed).
     *
     * @param keyValues alternating keys and values
     * @return mutable map
     */
    public static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put((String) keyValues[i], keyValues[i + 1]);
        }
        return out;
    }

    /**
     * Polls a condition (fire-and-forget work runs on executors; Python yields the event loop).
     *
     * @param condition condition
     * @param timeoutMillis upper bound
     * @return whether the condition became true
     */
    public static boolean await(BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            sleep(10);
        }
        return condition.getAsBoolean();
    }

    /**
     * {@code asyncio.sleep} for the test thread.
     *
     * @param millis milliseconds
     */
    public static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", exc);
        }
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
