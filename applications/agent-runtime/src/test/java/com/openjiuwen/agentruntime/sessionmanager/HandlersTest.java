/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.SCOPE;
import static com.openjiuwen.agentruntime.sessionmanager.SmRuntimeFixture.map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.Errors;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.Main;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.runtime.foundation.db.SQLiteHandler;
import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.ResponseEnvelope;

import io.lettuce.core.RedisCommandTimeoutException;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * Port of tests/integration/test_route_flow.py::test_route_idempotent_replay_via_handler_idempotency and
 * tests/integration/test_infra_faults.py, plus the
 * HTTP contract of session_manager/handlers.py checked through a MockMvc standalone setup (envelope wrapping,
 * business error envelopes with their HTTP status, infra failures as 503 STATE_UNAVAILABLE, 422 body
 * validation).
 *
 * @since 2026-12-18
 */
class HandlersTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @BeforeAll
    static void registerCodes() {
        // main registers the business error codes at startup (AgentRuntimeWiring)
        Errors.registerCodes();
    }

    @SuppressWarnings("unchecked")
    private static Handlers handlers(SessionOrchestrator orchestrator, ConfigStore configStore,
        ResourceManagerFacade rmFacade, SessionState smState, MemoryKeys memoryKeys) {
        ObjectProvider<LinkMTLSConfig> noLink = mock(ObjectProvider.class);
        Main.RequestPipeline pipeline = new Main.RequestPipeline((id, env, next) -> next.get(), "inst-test");
        return new Handlers(orchestrator, configStore, rmFacade, memoryKeys, noLink, smState, pipeline);
    }

    private static Handlers handlers(SmRuntimeFixture rt, MemoryKeys memoryKeys) {
        return handlers(rt.orchestrator, rt.configStore, rt.rmFacade, rt.smState, memoryKeys);
    }

    private static Map<String, Object> routeBody(String requestId, String sessionId) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("group_id", "grp");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", requestId);
        metadata.put("session_id", sessionId);
        metadata.put("user_id", "user");
        metadata.put("bot_id", "bot");
        metadata.put("extra", extra);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "route");
        body.put("metadata", metadata);
        body.put("rawdata", new LinkedHashMap<>());
        return body;
    }

    @Test
    void handleRoute_sameRequestId_replaysCachedResultWithoutSecondSlot() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            MemoryKeys memoryKeys = mock(MemoryKeys.class);
            Handlers h = handlers(rt, memoryKeys);
            rt.seedTemplate(Map.of());
            Envelope<Map<String, Object>> env = Envelope.fromDict(routeBody("req-idem-1", "sess_1"));
            // When
            Object first = h.handleRoute(env);
            Object second = h.handleRoute(env);
            // Then: the retry is an idempotent replay (ResponseEnvelope) and takes one slot only
            verify(memoryKeys, times(1)).ensureMemoryKey("grp", "bot", "user");
            assertThat(first).isInstanceOf(Map.class);
            assertThat(second).isInstanceOf(ResponseEnvelope.class);
            assertThat(((ResponseEnvelope) second).rawdata().get("pod_id"))
                .isEqualTo(((Map<?, ?>) first).get("pod_id"));
            assertThat(rt.redis.opsForSet().size(rt.smState.k().scopeSessions(SCOPE))).isEqualTo(1L);
        }
    }

    @Test
    void postRoute_validEnvelope_returnsOkEnvelope() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            // When / Then
            mvc.perform(post("/api/session/route").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(routeBody("req-http-1", "sess_http"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.type").value("route"))
                .andExpect(jsonPath("$.metadata.request_id").value("req-http-1"))
                .andExpect(jsonPath("$.rawdata.pod_id").isNotEmpty())
                .andExpect(jsonPath("$.rawdata.pod_sse_url").isNotEmpty())
                .andExpect(jsonPath("$.error_code").value(nullValue()));
        }
    }

    @Test
    void postRoute_missingUserId_returns400ValidationEnvelope() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            rt.seedTemplate(Map.of());
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-http-2", "sess_x");
            ((Map<?, ?>) body.get("metadata")).remove("user_id");
            // When / Then
            mvc.perform(post("/api/session/route").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error_code").value("VALIDATION"))
                .andExpect(jsonPath("$.rawdata").isEmpty());
        }
    }

    @Test
    void postTouch_unknownSession_returnsTouchedFalse() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-touch", "ghost");
            body.put("type", "touch");
            // When / Then
            mvc.perform(post("/api/session/touch").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.rawdata.touched").value(false));
        }
    }

    @Test
    void postTouch_redisConnectionFailure_returns503StateUnavailable() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: a connection-level Redis error inside the orchestrator
            SessionOrchestrator broken = mock(SessionOrchestrator.class);
            when(broken.touch(anyString())).thenThrow(new RedisConnectionFailureException("boom"));
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                handlers(broken, rt.configStore, rt.rmFacade, rt.smState, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-infra", "sess_1");
            body.put("type", "touch");
            // When / Then
            mvc.perform(post("/api/session/touch").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error_code").value("STATE_UNAVAILABLE"))
                .andExpect(jsonPath("$.error_message").value("state backend unavailable: ConnectionError: boom"))
                .andExpect(jsonPath("$.retry_after").value(1));
        }
    }

    @Test
    void postRebind_emptyFrom_returns400() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-rebind", "");
            body.put("type", "rebind");
            // When / Then
            mvc.perform(post("/api/session/rebind").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION"))
                .andExpect(jsonPath("$.error_message").value("rebind requires from_session_id"));
        }
    }

    @Test
    void postRoute_missingMetadata_returns422() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("rawdata", new LinkedHashMap<>());
            // When / Then
            mvc.perform(post("/api/session/route").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail[0].type").value("missing"))
                .andExpect(jsonPath("$.detail[0].loc[1]").value("metadata"));
        }
    }

    @Test
    void postRegisterPods_fullModeWithScalarPods_modeCheckWinsWith400() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: pods is a non-iterable scalar; Python validates the deploy mode before iterating it
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-reg", "s");
            body.put("type", "register_pods");
            Map<String, Object> rawdata = new LinkedHashMap<>();
            rawdata.put("scope_id", SCOPE);
            rawdata.put("pods", 5);
            body.put("rawdata", rawdata);
            // When / Then
            mvc.perform(post("/api/session/register_pods").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error_code").value("VALIDATION"));
        }
    }

    @Test
    void postRegisterPods_routingModeWithScalarPods_returns500TypeError() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.routing()) {
            // Given
            rt.seedTemplate(map());
            MockMvc mvc = MockMvcBuilders.standaloneSetup(handlers(rt, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-reg2", "s");
            body.put("type", "register_pods");
            Map<String, Object> rawdata = new LinkedHashMap<>();
            rawdata.put("scope_id", SCOPE);
            rawdata.put("pods", 5);
            body.put("rawdata", rawdata);
            // When / Then: iterating an int is a TypeError -> internal error envelope
            mvc.perform(post("/api/session/register_pods").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.ok").value(false))
                .andExpect(jsonPath("$.error_message").value("'int' object is not iterable"));
        }
    }

    @Test
    void postCleanup_emptyStrings_passNullFilters() throws Exception {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: Python passes rawdata.get(...) or None
            ResourceManagerFacade rm = mock(ResourceManagerFacade.class);
            when(rm.cleanup(any(), any())).thenReturn(3);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                handlers(rt.orchestrator, rt.configStore, rm, rt.smState, mock(MemoryKeys.class))).build();
            Map<String, Object> body = routeBody("req-clean", "s");
            body.put("type", "cleanup");
            Map<String, Object> rawdata = new LinkedHashMap<>();
            rawdata.put("namespace", "");
            rawdata.put("label_selector", "");
            body.put("rawdata", rawdata);
            // When / Then
            mvc.perform(post("/api/session/cleanup").contentType(MediaType.APPLICATION_JSON)
                    .content(JSON.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rawdata.cleaned").value(3));
            verify(rm).cleanup(null, null);
        }
    }

    // ---------------------------------------------------------------- port of test_infra_faults.py

    private static Envelope<Map<String, Object>> faultEnvelope(String msgType, String sessionId,
        Map<String, Object> rawdata) {
        Map<String, Object> body = routeBody("req-" + UUID.randomUUID().toString().substring(0, 8), sessionId);
        body.put("type", msgType);
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) body.get("metadata");
        meta.put("user_id", "u");
        meta.put("bot_id", "b");
        meta.put("extra", new LinkedHashMap<>(Map.of("group_id", "g")));
        body.put("rawdata", rawdata);
        return Envelope.fromDict(body);
    }

    private static void assertStateUnavailable(Object resp) {
        assertThat(resp).isInstanceOf(ResponseEnvelope.class);
        ResponseEnvelope env = (ResponseEnvelope) resp;
        assertThat(env.ok()).isFalse();
        assertThat(env.errorCode()).isEqualTo("STATE_UNAVAILABLE");
        assertThat(env.retryAfter()).isEqualTo(1);
    }

    @Test
    void handleRoute_redisConnectionLostInEval_returns503Envelope() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the ROUTE_PLACE EVAL fails at connection level
            rt.seedTemplate(map());
            SessionState broken = spy(rt.smState);
            doThrow(new RedisConnectionFailureException("connection lost")).when(broken)
                .routePlace(anyString(), anyString(), anyLong(), anyLong(), anyLong(), anyLong(), anyLong(),
                    anyLong());
            Handlers h = handlers(rt.newOrchestrator(broken, rt.rmFacade), rt.configStore, rt.rmFacade,
                rt.smState, mock(MemoryKeys.class));
            // When
            Object resp = h.handleRoute(faultEnvelope("route", "sess-outage", new LinkedHashMap<>()));
            // Then
            assertStateUnavailable(resp);
            assertThat(((ResponseEnvelope) resp).errorMessage()).contains("ConnectionError");
        }
    }

    @Test
    void handleTouch_redisTimeout_returns503Envelope() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: a Lettuce command timeout, translated by Spring Data Redis
            SessionState broken = spy(rt.smState);
            doThrow(new QueryTimeoutException("timeout", new RedisCommandTimeoutException("timeout")))
                .when(broken).touch(anyString(), anyLong(), anyLong());
            Handlers h = handlers(rt.newOrchestrator(broken, rt.rmFacade), rt.configStore, rt.rmFacade,
                rt.smState, mock(MemoryKeys.class));
            // When
            Object resp = h.handleTouch(faultEnvelope("touch", "sess-outage", new LinkedHashMap<>()));
            // Then
            assertStateUnavailable(resp);
            assertThat(((ResponseEnvelope) resp).errorMessage())
                .isEqualTo("state backend unavailable: TimeoutError: timeout");
        }
    }

    @Test
    void handleConfigSync_dbLocked_returns503OperationalError() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: SQLite "database is locked" is an OperationalError in Python
            ConfigStore locked = mock(ConfigStore.class);
            when(locked.configSync(any())).thenThrow(new CannotAcquireLockException("database is locked"));
            Handlers h = handlers(rt.orchestrator, locked, rt.rmFacade, rt.smState, mock(MemoryKeys.class));
            // When
            Object resp = h.handleConfigSync(faultEnvelope("config_sync", "sess-fault", new LinkedHashMap<>()));
            // Then
            assertStateUnavailable(resp);
            assertThat(((ResponseEnvelope) resp).errorMessage())
                .isEqualTo("state backend unavailable: OperationalError: database is locked");
        }
    }

    @Test
    void handleConfigSync_dbOutage_returns503Envelope() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: reading the old state from the DB fails at connection level
            rt.seedTemplate(map());
            SQLiteHandler brokenDb = spy(rt.db);
            doThrow(new DataAccessResourceFailureException("db down")).when(brokenDb)
                .listRecords(anyString(), any(), anyInt(), anyInt());
            ConfigStore store = new ConfigStore(brokenDb, rt.smState);
            Handlers h = handlers(rt.orchestrator, store, rt.rmFacade, rt.smState, mock(MemoryKeys.class));
            Map<String, Object> template = new LinkedHashMap<>();
            template.put("template_id", "tpl-fault");
            template.put("agent_image", "agentserver:1.0");
            template.put("namespace", "default");
            template.put("scope_concurrency", 3);
            template.put("pod_concurrency", 2);
            template.put("session_ttl", 60);
            template.put("pod_ttl", 300);
            template.put("min_idle_pods", 0);
            Map<String, Object> scope = new LinkedHashMap<>();
            scope.put("scope_id", "scope-fault");
            scope.put("index", 0);
            scope.put("template_id", "tpl-fault");
            scope.put("routing_rules", "");
            Map<String, Object> payload = SplitSyncPayload.of(List.of(template), List.of(scope));
            // When
            Object resp = h.handleConfigSync(faultEnvelope("config_sync", "sess-fault", payload));
            // Then
            assertStateUnavailable(resp);
        }
    }

    @Test
    void handleRoute_idempotencyCacheWriteFails_successStillReturnedAndLogged() {
        try (SmRuntimeFixture rt = SmRuntimeFixture.full()) {
            // Given: the guard is acquired but storing the result fails
            rt.seedTemplate(map());
            @SuppressWarnings("unchecked")
            ValueOperations<String, String> ops = mock(ValueOperations.class);
            when(ops.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
            doThrow(new IllegalStateException("cache write lost")).when(ops)
                .set(anyString(), anyString(), any(Duration.class));
            StringRedisTemplate redis = spy(rt.redis);
            doReturn(ops).when(redis).opsForValue();
            SessionState idemState = spy(rt.smState);
            doReturn(redis).when(idemState).redis();
            Handlers h = handlers(rt.orchestrator, rt.configStore, rt.rmFacade, idemState, mock(MemoryKeys.class));
            ListAppender<ILoggingEvent> logs = SmRedisFixture.captureLogs(Handlers.class);
            try {
                // When
                Object result = h.handleRoute(faultEnvelope("route", "sess-idem", new LinkedHashMap<>()));
                // Then
                assertThat(result).isInstanceOf(Map.class);
                assertThat(String.valueOf(((Map<?, ?>) result).get("pod_sse_url"))).startsWith("http://");
                assertThat(String.valueOf(((Map<?, ?>) result).get("pod_id"))).startsWith("agentserver-");
                assertThat(SmRedisFixture.messages(logs))
                    .anyMatch(m -> m.contains("idempotency cache write failed"));
            } finally {
                SmRedisFixture.releaseLogs(Handlers.class, logs);
            }
        }
    }
}
