/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import com.openjiuwen.agentruntime.LocalRedisServer;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule;
import com.openjiuwen.agentruntime.sessionmanager.SMKeys;
import com.openjiuwen.agentruntime.sessionmanager.SessionManagerFacade;
import com.openjiuwen.agentruntime.sessionmanager.SessionOrchestrator;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Test harness: port of the shared fixtures of agent_runtime/tests/conftest.py ({@code redis_client},
 * {@code rm_state}, {@code db_handler}, {@code k8s}, class {@code Runtime}, {@code split_sync_payload}).
 *
 * <p>Full component wiring: SM (orchestrator / facade / config_store) + RM (orchestrator / sweeper / facade) +
 * FakeK8s sharing one in-process Redis (jedis-mock, the counterpart of fakeredis) and one SQLite file.
 */
final class RmRuntime implements AutoCloseable {

    /** Python {@code rm_key_prefix()} with an empty user prefix. */
    static final String RM_PREFIX = "{resource_manager}";

    /** Python {@code sm_key_prefix()} with an empty user prefix. */
    static final String SM_PREFIX = "{session_manager}";

    final RedisFixture redisFixture;

    final StringRedisTemplate redis;

    final SQLiteHandler db;

    final FakeK8sPodClient k8s;

    final SessionState smState;

    final ResourceState rmState;

    final SessionManagerFacade smFacade;

    final ResourceOrchestrator rmOrchestrator;

    final ResourceManagerFacade rmFacade;

    final ConfigStore configStore;

    final SessionOrchestrator orchestrator;

    final ResourceSweeper rmSweeper;

    private RmRuntime(RedisFixture redisFixture, SQLiteHandler db, String deployMode) {
        this.redisFixture = redisFixture;
        this.redis = redisFixture.redis;
        this.db = db;
        this.k8s = new FakeK8sPodClient();
        this.smState = new SessionState(redis, new SMKeys(SM_PREFIX), null);
        this.rmState = new ResourceState(redis, new RMKeys(RM_PREFIX), null);
        this.smFacade = new SessionManagerFacade(smState);
        this.rmOrchestrator = new ResourceOrchestrator(rmState, k8s,
            new ResourceOrchestrator.Options(null, null, deployMode, smFacade), Clock.systemUTC());
        this.rmFacade = new ResourceManagerFacade(rmOrchestrator);
        this.configStore = new ConfigStore(db, smState, new ConfigStore.Callbacks(
            rmFacade::updatePoolConfig,
            rmFacade::knownScopeIds,
            rmFacade::bumpGeneration,
            rmFacade::sunsetPendingPods,
            rmFacade::declaredPods,
            rmFacade::dropDeclared));
        this.orchestrator = new SessionOrchestrator(smState, configStore, rmFacade,
            new SessionOrchestrator.Options(60, null, deployMode), Clock.systemUTC());
        this.rmSweeper = new ResourceSweeper(rmState, k8s, smFacade, rmOrchestrator,
            ResourceSweeper.HEALTH_FAIL_THRESHOLD, null, deployMode, Clock.systemUTC());
    }

    /**
     * Python fixture {@code runtime}: full wiring in {@code full} deploy mode.
     *
     * @param tmpDir temp dir for the SQLite file
     * @return the runtime
     */
    static RmRuntime start(Path tmpDir) {
        RedisFixture redisFixture = RedisFixture.start();
        // File-backed SQLite (an in-memory database loses tables across pooled connections)
        SQLiteHandler db = new SQLiteHandler(tmpDir.resolve("test.db").toString());
        db.connect();
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_TEMPLATE_TABLE_DEF);
        db.initTable(ConfigStoreModule.SERVICE_CONFIG_CONTAINER_TABLE_DEF);
        db.initTable(ConfigStoreModule.ROUTING_SCOPE_TABLE_DEF);
        return new RmRuntime(redisFixture, db, "full");
    }

    /**
     * Python {@code Runtime.seed_template}: full push of one template + one catch-all scope (empty
     * routing_rules expression).
     *
     * @param overrides template overrides (legacy inline spelling)
     */
    void seedTemplate(Map<String, Object> overrides) {
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("template_id", "tpl-1");
        template.put("agent_image", "agentserver:1.0");
        template.put("namespace", "default");
        template.put("scope_concurrency", 3);
        template.put("pod_concurrency", 2);
        template.put("session_ttl", 60);
        template.put("pod_ttl", 300);
        template.put("min_idle_pods", 0);
        template.putAll(overrides);
        configStore.configSync(splitSyncPayload(List.of(template), List.of(scope("scope-main", "tpl-1"))));
    }

    /** {@link #seedTemplate(Map)} without overrides. */
    void seedTemplate() {
        seedTemplate(Map.of());
    }

    /**
     * Python {@code Runtime.route} with the default identity.
     *
     * @param sessionId session id
     * @return route result
     */
    Map<String, Object> route(String sessionId) {
        return orchestrator.route("req-" + sessionId, sessionId, "grp", "bot", "user");
    }

    /** Scope row of a config_sync payload. */
    static Map<String, Object> scope(String scopeId, String templateId) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("scope_id", scopeId);
        row.put("index", 0);
        row.put("template_id", templateId);
        row.put("routing_rules", "");
        return row;
    }

    /**
     * Python {@code split_sync_payload}, reduced to the legacy keys these tests use: legacy inline templates ->
     * three-part {@code {containers, templates, scopes}} config_sync payload. Main container id =
     * {@code c-{template_id}}.
     *
     * @param templates legacy inline templates
     * @param scopes scope rows
     * @return payload
     */
    static Map<String, Object> splitSyncPayload(List<Map<String, Object>> templates,
        List<Map<String, Object>> scopes) {
        List<Map<String, Object>> containers = new ArrayList<>();
        List<Map<String, Object>> splitTemplates = new ArrayList<>();
        for (Map<String, Object> t : templates) {
            String tid = String.valueOf(t.get("template_id"));
            Object ssePort = t.getOrDefault("sse_port", 8080);
            Object containerPort = t.getOrDefault("container_port", 8080);
            List<Map<String, Object>> ports = new ArrayList<>();
            ports.add(new LinkedHashMap<>(Map.of("name", "sse", "containerPort", ssePort)));
            if (!containerPort.equals(ssePort)) {
                ports.add(new LinkedHashMap<>(Map.of("name", "http", "containerPort", containerPort)));
            }
            Map<String, Object> httpGet = new LinkedHashMap<>();
            httpGet.put("path", t.getOrDefault("health_path", "/health"));
            httpGet.put("port", ssePort);
            Map<String, Object> probe = new LinkedHashMap<>();
            probe.put("httpGet", httpGet);
            probe.put("initialDelaySeconds", t.getOrDefault("readiness_initial_delay", 5));
            probe.put("periodSeconds", t.getOrDefault("readiness_period", 5));
            Map<String, Object> main = new LinkedHashMap<>();
            main.put("container_id", "c-" + tid);
            main.put("name", t.getOrDefault("container_name", "agent"));
            main.put("image", t.getOrDefault("agent_image", ""));
            main.put("ports", ports);
            main.put("readinessProbe", probe);
            containers.add(main);

            Map<String, Object> template = new LinkedHashMap<>();
            for (String key : List.of("template_id", "template_name", "description", "enabled", "data",
                "namespace", "pod_name", "sse_path", "kubeconfig", "ready_timeout", "ready_poll_interval",
                "scope_concurrency", "pod_concurrency", "session_ttl", "pod_ttl", "min_idle_pods")) {
                if (t.containsKey(key)) {
                    template.put(key, t.get(key));
                }
            }
            template.put("main_container_id", "c-" + tid);
            splitTemplates.add(template);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("containers", containers);
        payload.put("templates", splitTemplates);
        payload.put("scopes", scopes);
        return payload;
    }

    @Override
    public void close() {
        try {
            configStore.close();
        } finally {
            try {
                db.disconnect();
            } finally {
                redisFixture.close();
            }
        }
    }

    /**
     * Python fixtures {@code redis_client} + {@code rm_state}: one in-process Redis and the RM state on it.
     */
    static final class RedisFixture implements AutoCloseable {
        final LocalRedisServer server;

        final LettuceConnectionFactory factory;

        final StringRedisTemplate redis;

        private RedisFixture(LocalRedisServer server, LettuceConnectionFactory factory) {
            this.server = server;
            this.factory = factory;
            this.redis = new StringRedisTemplate(factory);
        }

        static RedisFixture start() {
            LocalRedisServer server = LocalRedisServer.start();
            LettuceConnectionFactory factory = server.connectionFactory();
            factory.afterPropertiesSet();
            factory.start();
            return new RedisFixture(server, factory);
        }

        /** Python {@code ResourceState(redis_client)} with the default keys. */
        ResourceState rmState() {
            return new ResourceState(redis, new RMKeys(RM_PREFIX), null);
        }

        @Override
        public void close() {
            try {
                factory.destroy();
            } finally {
                server.close();
            }
        }
    }
}
