/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import static com.openjiuwen.agentruntime.IntegrationRuntime.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import com.openjiuwen.agentruntime.sessionmanager.ConfigStore;
import com.openjiuwen.agentruntime.sessionmanager.Handlers;
import com.openjiuwen.agentruntime.sessionmanager.MemoryKeys;
import com.openjiuwen.agentruntime.sessionmanager.SMKeys;
import com.openjiuwen.agentruntime.sessionmanager.SessionOrchestrator;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;

/**
 * Port of tests/integration/test_infra_faults.py.
 *
 * <p>Infrastructure fault injection (2026-09 robustness hardening): the error contract when Redis / the DB itself
 * breaks - connection-level Redis errors give 503 STATE_UNAVAILABLE with retry_after=1 (not an internal 500, the
 * LB/client retry semantics depend on the distinction), the same for the DB, and a failed idempotency cache
 * write does not swallow a successful routing result.
 *
 * <p>The Python test calls the handler coroutines with a stub idempotency guard; here the real controller
 * ({@link Handlers}) runs over the harness collaborators, with the failing piece replaced by a Mockito spy.
 *
 * @since 2026-12-18
 */
class InfraFaultsTest {
    private static Map<String, Object> envelope(String type, String sessionId, Map<String, Object> rawdata) {
        return AppHarness.envelope(type, sessionId, "g", "b", "u", rawdata, null);
    }

    private static Handlers handlers(IntegrationRuntime rt, SessionOrchestrator orchestrator, ConfigStore store,
        SessionState state) {
        // main.py registers the business error code -> HTTP status table at import (AgentRuntimeWiring here)
        Errors.registerCodes();
        return new Handlers(orchestrator, store, rt.rmFacade, new MemoryKeys(new MockEnvironment()),
            new StaticListableBeanFactory().getBeanProvider(LinkMTLSConfig.class), state,
            new Main.RequestPipeline(Metrics.requestMetricsMiddleware(new MetricsRegistry()), "inst-faults"));
    }

    /** A session state whose Redis client is a spy (the orchestrator path), keys as the harness. */
    private static SessionState spiedState(StringRedisTemplate spyRedis) {
        return new SessionState(spyRedis, new SMKeys(Config.smKeyPrefix("")), Boolean.TRUE);
    }

    private static SessionOrchestrator orchestrator(IntegrationRuntime rt, SessionState state) {
        return new SessionOrchestrator(state, rt.configStore, rt.rmFacade,
            new SessionOrchestrator.Options(60, null, "full"), Clock.systemUTC());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(ResponseEntity<Object> resp) {
        return (Map<String, Object>) resp.getBody();
    }

    private static void assertStateUnavailable(ResponseEntity<Object> resp) {
        assertThat(resp.getStatusCode().value()).as(String.valueOf(resp.getBody())).isEqualTo(503);
        assertThat(body(resp)).containsEntry("ok", false).containsEntry("error_code", "STATE_UNAVAILABLE")
            .containsEntry("retry_after", 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void route_redisEvalConnectionError_503StateUnavailable() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given EVAL fails with a connection-level error
            rt.seedTemplate(Map.of());
            StringRedisTemplate spyRedis = spy(rt.redis);
            doThrow(new RedisConnectionFailureException("connection lost"))
                .when(spyRedis).execute(any(RedisScript.class), anyList(), any(Object[].class));
            SessionState state = spiedState(spyRedis);
            // When
            ResponseEntity<Object> resp = handlers(rt, orchestrator(rt, state), rt.configStore, state)
                .route(envelope("route", "sess-outage", null));
            // Then
            assertStateUnavailable(resp);
            assertThat((String) body(resp).get("error_message")).contains("ConnectionError");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void touch_redisEvalTimeout_503StateUnavailable() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given EVAL times out (redis-py TimeoutError)
            StringRedisTemplate spyRedis = spy(rt.redis);
            doThrow(new QueryTimeoutException("timeout", new io.lettuce.core.RedisCommandTimeoutException("timeout")))
                .when(spyRedis).execute(any(RedisScript.class), anyList(), any(Object[].class));
            SessionState state = spiedState(spyRedis);
            // When
            ResponseEntity<Object> resp = handlers(rt, orchestrator(rt, state), rt.configStore, state)
                .touch(envelope("touch", "sess-outage", null));
            // Then
            assertStateUnavailable(resp);
            assertThat((String) body(resp).get("error_message")).contains("TimeoutError");
        }
    }

    @Test
    void configSync_dbOutage_503StateUnavailable() {
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given the DB fails at the first read of the old state (SQLAlchemy OperationalError)
            rt.seedTemplate(Map.of());
            SQLiteHandler spyDb = spy(rt.db);
            doThrow(new DataAccessResourceFailureException("db down"))
                .when(spyDb).listRecords(anyString(), any(), anyInt(), anyInt());
            ConfigStore store = new ConfigStore(spyDb, rt.smState, new ConfigStore.Callbacks(
                rt.rmFacade::updatePoolConfig, rt.rmFacade::knownScopeIds, rt.rmFacade::bumpGeneration,
                rt.rmFacade::sunsetPendingPods, rt.rmFacade::declaredPods, rt.rmFacade::dropDeclared),
                Clock.systemUTC());
            Map<String, Object> template = map("template_id", "tpl-fault", "agent_image", "agentserver:1.0",
                "namespace", "default", "scope_concurrency", 3, "pod_concurrency", 2, "session_ttl", 60,
                "pod_ttl", 300, "min_idle_pods", 0);
            try {
                // When
                ResponseEntity<Object> resp = handlers(rt, rt.orchestrator, store, rt.smState).configSync(
                    envelope("config_sync", "sess-fault", IntegrationRuntime.splitSyncPayload(List.of(template),
                        List.of(IntegrationRuntime.scope("scope-fault", 0, "tpl-fault", "")))));
                // Then
                assertStateUnavailable(resp);
            } finally {
                store.close();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void route_idempotencyCacheWriteFails_successStillReturned() {
        Logger logger = (Logger) LoggerFactory.getLogger(Handlers.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try (IntegrationRuntime rt = IntegrationRuntime.full()) {
            // Given the idempotency result write fails
            rt.seedTemplate(Map.of());
            StringRedisTemplate spyRedis = spy(rt.redis);
            ValueOperations<String, String> ops = spy(rt.redis.opsForValue());
            doThrow(new IllegalStateException("cache write lost"))
                .when(ops).set(anyString(), anyString(), any(Duration.class));
            doReturn(ops).when(spyRedis).opsForValue();
            SessionState state = spiedState(spyRedis);
            // When
            ResponseEntity<Object> resp = handlers(rt, orchestrator(rt, state), rt.configStore, state)
                .route(envelope("route", "sess-idem", null));
            // Then the successful response is returned and the failure is logged
            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            Map<String, Object> rawdata = (Map<String, Object>) body(resp).get("rawdata");
            assertThat((String) rawdata.get("pod_sse_url")).startsWith("http://");
            assertThat((String) rawdata.get("pod_id")).startsWith("agentserver-");
            assertThat(appender.list).as("the write failure must leave a trace")
                .anyMatch(e -> e.getFormattedMessage().contains("idempotency cache write failed"));
        } finally {
            logger.detachAppender(appender);
        }
    }
}
