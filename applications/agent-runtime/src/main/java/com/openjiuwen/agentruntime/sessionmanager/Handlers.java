/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agentruntime.AgentRuntimeError;
import com.openjiuwen.agentruntime.LinkMTLSConfig;
import com.openjiuwen.agentruntime.Main;
import com.openjiuwen.agentruntime.StateUnavailable;
import com.openjiuwen.agentruntime.resourcemanager.ResourceManagerFacade;
import com.openjiuwen.runtime.service.Envelope;
import com.openjiuwen.runtime.service.ErrorCode;
import com.openjiuwen.runtime.service.Errors;
import com.openjiuwen.runtime.service.FrameworkError;
import com.openjiuwen.runtime.service.Metadata;
import com.openjiuwen.runtime.service.ResponseEnvelope;

import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Port of agent_runtime/session_manager/handlers.py.
 *
 * <p>External SM HTTP handlers (exactly 8 endpoints, prefix {@code /api/session}):
 * <ul>
 *   <li>route - synchronous routing plus quota reservation (idempotency key = metadata.request_id)</li>
 *   <li>touch - keep-alive / EOS</li>
 *   <li>rebind - atomically rebinds the temporary session.create key to the real id (empty to = evict;
 *       Lua-idempotent)</li>
 *   <li>config_sync - full configuration push from Claw Manager (containers + templates + scopes)</li>
 *   <li>config_refresh - forced refresh: graceful sunset of all scope pods, rebuilt from the stored
 *       configuration (no payload)</li>
 *   <li>cleanup - operator batch deletion of pods (handler lives in SM, delegates to rm_facade.cleanup)</li>
 *   <li>register_pods - routing mode: declare and register externally pre-built pods (they join the pool
 *       after probing)</li>
 *   <li>deregister_pods - routing mode: deregister external pods (evicts sessions; never deletes
 *       physically)</li>
 * </ul>
 *
 * <p>The service objects (orchestrator / config_store / rm_facade) are injected beans; the handlers
 * keep no mutable module state. Business exceptions are mapped here to error envelopes carrying
 * retry_after.
 *
 * <p>Each endpoint also reproduces the generic envelope REST adapter of the Python service framework
 * ({@code service/server/rest_adapter.py} + {@code routing/router.py}): the body is the envelope
 * {@code {type, metadata, rawdata, version}}, a dict result is wrapped into an {@code ok=true}
 * {@link ResponseEnvelope}, framework errors become error envelopes, and the HTTP status of a failed
 * envelope comes from {@link Errors#httpStatusFor(String)}. The route idempotency guard reproduces
 * {@code service/context/primitives/idempotency.py} on the SM key namespace ({@code <sm prefix>:idem}).
 *
 * @since 2026-12-18
 */
@RestController
public class Handlers {
    /** Route result cache window in seconds (same as the framework default). */
    public static final int IDEMPOTENCY_WINDOW = 60;

    /** REST prefix of the single App (port 8091). */
    public static final String SERVICE_PREFIX = "/api/session";

    private static final Logger LOG = LoggerFactory.getLogger(Handlers.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private static final double NANOS_PER_MILLI = 1_000_000.0;

    /** Exception class of the xerial SQLite JDBC driver (runtime dependency, matched by name). */
    private static final String SQLITE_EXCEPTION_CLASS = "org.sqlite.SQLiteException";

    /** Mask of the primary SQLite result code inside an extended code. */
    private static final int SQLITE_PRIMARY_CODE_MASK = 0xff;

    /**
     * SQLite result codes that CPython {@code sqlite3} raises as {@code OperationalError}: ERROR, PERM, ABORT,
     * BUSY, LOCKED, READONLY, INTERRUPT, IOERR, FULL, CANTOPEN, PROTOCOL, EMPTY, SCHEMA.
     */
    private static final Set<Integer> SQLITE_OPERATIONAL_CODES = Set.of(1, 3, 4, 5, 6, 8, 9, 10, 13, 14, 15, 16, 17);

    /** SQLite result codes that CPython {@code sqlite3} raises as {@code InterfaceError}: MISUSE, RANGE. */
    private static final Set<Integer> SQLITE_INTERFACE_CODES = Set.of(21, 25);

    private static final int STATUS_OK = 200;

    private static final int STATUS_UNPROCESSABLE = 422;

    private static final Pattern PY_FLOAT = Pattern.compile(
        "[+-]?(?:(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?|(?i:inf|infinity|nan))");

    private static final List<String> OPTIONAL_METADATA_STRINGS = List.of(
        "user_id", "chat_id", "session_id", "bot_id", "channel", "trace_id", "instance_id");

    private final SessionOrchestrator orchestrator;

    private final ConfigStore configStore;

    private final ResourceManagerFacade rmFacade;

    private final MemoryKeys memoryKeys;

    private final ObjectProvider<LinkMTLSConfig> linkMtls;

    private final SessionState smState;

    private final Main.RequestPipeline pipeline;

    /**
     * Creates the controller.
     *
     * @param orchestrator session orchestrator
     * @param configStore routing configuration store
     * @param rmFacade in-process resource manager facade
     * @param memoryKeys Agent Memory tenant preparation
     * @param linkMtls link mTLS configuration (optional, Python {@code getattr(sysctx, "link_mtls", None)})
     * @param smState session manager state (provides the Redis client and the SM key prefix)
     * @param pipeline router middleware and serving instance ({@code app.use(...)} + {@code ctx.sysctx})
     */
    public Handlers(
        SessionOrchestrator orchestrator,
        ConfigStore configStore,
        ResourceManagerFacade rmFacade,
        MemoryKeys memoryKeys,
        ObjectProvider<LinkMTLSConfig> linkMtls,
        SessionState smState,
        Main.RequestPipeline pipeline) {
        this.orchestrator = orchestrator;
        this.configStore = configStore;
        this.rmFacade = rmFacade;
        this.memoryKeys = memoryKeys;
        this.linkMtls = linkMtls;
        this.smState = smState;
        this.pipeline = pipeline;
    }

    // -------------------------------------------------------------- endpoints

    /**
     * POST /api/session/route: synchronous routing plus quota reservation.
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/route")
    public ResponseEntity<Object> route(@RequestBody(required = false) Object body) {
        return dispatch("route", body, this::handleRoute);
    }

    /**
     * POST /api/session/touch: keep-alive / EOS, refreshes ageing.
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/touch")
    public ResponseEntity<Object> touch(@RequestBody(required = false) Object body) {
        return dispatch("touch", body, this::handleTouch);
    }

    /**
     * POST /api/session/rebind: atomically rebinds the temporary session.create key to the real id
     * (empty to = evict).
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/rebind")
    public ResponseEntity<Object> rebind(@RequestBody(required = false) Object body) {
        return dispatch("rebind", body, this::handleRebind);
    }

    /**
     * POST /api/session/config_sync: full configuration push (containers + templates + scopes).
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/config_sync")
    public ResponseEntity<Object> configSync(@RequestBody(required = false) Object body) {
        return dispatch("config_sync", body, this::handleConfigSync);
    }

    /**
     * POST /api/session/config_refresh: forced refresh, graceful sunset of all scope pods rebuilt from
     * the stored configuration (no payload).
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/config_refresh")
    public ResponseEntity<Object> configRefresh(@RequestBody(required = false) Object body) {
        return dispatch("config_refresh", body, this::handleConfigRefresh);
    }

    /**
     * POST /api/session/cleanup: operator batch deletion of AgentServer pods.
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/cleanup")
    public ResponseEntity<Object> cleanup(@RequestBody(required = false) Object body) {
        return dispatch("cleanup", body, this::handleCleanup);
    }

    /**
     * POST /api/session/register_pods: routing mode, declare and register externally pre-built pods
     * (only with AGENT_RUNTIME_DEPLOY_MODE=routing).
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/register_pods")
    public ResponseEntity<Object> registerPods(@RequestBody(required = false) Object body) {
        return dispatch("register_pods", body, this::handleRegisterPods);
    }

    /**
     * POST /api/session/deregister_pods: routing mode, deregister external pods (evicts sessions, no
     * physical deletion).
     *
     * @param body request envelope
     * @return response envelope
     */
    @PostMapping(SERVICE_PREFIX + "/deregister_pods")
    public ResponseEntity<Object> deregisterPods(@RequestBody(required = false) Object body) {
        return dispatch("deregister_pods", body, this::handleDeregisterPods);
    }

    // -------------------------------------------------------------- handlers

    /**
     * Python {@code handle_route}: {pod_sse_url, pod_id}; idempotent replay first.
     *
     * @param env request envelope
     * @return the result map or a response envelope
     */
    Object handleRoute(Envelope<Map<String, Object>> env) {
        Metadata metadata = env.metadata();
        String sessionId = orEmpty(metadata.sessionId());
        Object rawGroup = metadata.extra() == null ? null : metadata.extra().get("group_id");
        String groupId = truthy(rawGroup) ? pyStr(rawGroup) : "";
        String botId = orEmpty(metadata.botId());

        final long t0 = System.nanoTime();
        IdempotencyGuard guard;
        try {
            guard = acquireIdempotency(metadata.requestId(), IDEMPOTENCY_WINDOW);
        } catch (DataAccessException exc) {
            if (!isInfraFailure(exc)) {
                throw exc;
            }
            return infraFail(env, exc, "route", elapsedMs(t0),
                fields("session", sessionId, "request_id", metadata.requestId()));
        }
        if (!guard.acquired() && guard.cachedResult() != null) {
            LOG.info("route idempotent replay: request_id={}", metadata.requestId());
            ResponseEnvelope cached = guard.cachedResult();
            Map<String, Object> rawdata = new LinkedHashMap<>(cached.rawdata());
            rawdata.putAll(linkRouteMetadata());
            return new ResponseEnvelope(env.type(), env.metadata(), rawdata, true, null, null, null,
                Envelope.DEFAULT_VERSION);
        }
        Map<String, Object> result;
        try {
            result = orchestrator.route(metadata.requestId(), sessionId, groupId, botId, metadata.userId());
        } catch (AgentRuntimeError exc) {
            return fail(env, exc, "route", elapsedMs(t0),
                fields("session", sessionId, "request_id", metadata.requestId()));
        } catch (DataAccessException exc) {
            if (!isInfraFailure(exc)) {
                throw exc;
            }
            return infraFail(env, exc, "route", elapsedMs(t0),
                fields("session", sessionId, "request_id", metadata.requestId()));
        }
        memoryKeys.ensureMemoryKey(groupId, botId, orEmpty(metadata.userId()));
        result.putAll(linkRouteMetadata());
        ResponseEnvelope response = new ResponseEnvelope(env.type(), env.metadata(), result, true, null, null,
            null, Envelope.DEFAULT_VERSION);
        if (guard.acquired()) {
            try {
                storeIdempotentResult(guard, response);
            } catch (RuntimeException exc) {
                // Top-level boundary mirroring the Python "except Exception": a failed idempotency cache
                // write must not swallow the successful response. The only cost is that a replay with
                // the same request_id within the 60 s window re-runs route (session affinity renewal,
                // idempotent in itself), which beats turning a successful routing result into a 500.
                LOG.error("idempotency cache write failed, response still returned: request_id={}",
                    metadata.requestId(), exc);
            }
        }
        return result;
    }

    /**
     * Python {@code handle_touch}: {touched: bool} (false = session expired / missing).
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleTouch(Envelope<Map<String, Object>> env) {
        String sessionId = orEmpty(env.metadata().sessionId());
        Map<String, Object> logFields = fields("session", sessionId, "request_id", env.metadata().requestId());
        return guarded(env, "touch", logFields, () -> {
            boolean touched = orchestrator.touch(sessionId);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("touched", touched);
            return out;
        });
    }

    /**
     * Python {@code handle_config_sync}: {ok, *_synced/*_deleted, affected_scopes?}.
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleConfigSync(Envelope<Map<String, Object>> env) {
        Map<String, Object> rawdata = rawdataOf(env);
        Map<String, Object> logFields = fields(
            "templates", sizeOf(rawdata.get("templates")),
            "scopes", sizeOf(rawdata.get("scopes")),
            "request_id", env.metadata().requestId());
        final long t0 = System.nanoTime();
        Object result = guarded(env, "config_sync", logFields,
            () -> configStore.configSync(new LinkedHashMap<>(rawdata)));
        if (!(result instanceof ResponseEnvelope)) {
            LOG.info("config_sync ok: result={} at={} duration_ms={}",
                result, System.currentTimeMillis() / 1000L, fmtMs(elapsedMs(t0)));
        }
        return result;
    }

    /**
     * Python {@code handle_config_refresh}: {ok, scopes_refreshed, pods_sunset, generations}.
     *
     * <p>Payload-free endpoint (non-empty rawdata gives 400 VALIDATION); every existing pod of every
     * scope is gracefully sunset and rebuilt from the stored configuration, without accepting new
     * sessions there and without touching existing sessions.
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleConfigRefresh(Envelope<Map<String, Object>> env) {
        Map<String, Object> rawdata = rawdataOf(env);
        final long t0 = System.nanoTime();
        Object result = guarded(env, "config_refresh", fields("request_id", env.metadata().requestId()),
            () -> configStore.configRefresh(rawdata));
        if (!(result instanceof ResponseEnvelope)) {
            LOG.info("config_refresh ok: result={} duration_ms={}", result, fmtMs(elapsedMs(t0)));
        }
        return result;
    }

    /**
     * Python {@code handle_cleanup}: operator batch deletion of AgentServer pods, delegated to the RM
     * facade.
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleCleanup(Envelope<Map<String, Object>> env) {
        Map<String, Object> rawdata = rawdataOf(env);
        String namespace = truthy(rawdata.get("namespace")) ? pyStr(rawdata.get("namespace")) : null;
        String labelSelector = truthy(rawdata.get("label_selector")) ? pyStr(rawdata.get("label_selector")) : null;
        Map<String, Object> logFields = fields(
            "namespace", namespace == null ? "-" : namespace,
            "label_selector", labelSelector == null ? "-" : labelSelector,
            "request_id", env.metadata().requestId());
        final long t0 = System.nanoTime();
        return guarded(env, "cleanup", logFields, () -> {
            Object cleaned = rmFacade.cleanup(namespace, labelSelector);
            LOG.info("cleanup ok: namespace={} label_selector={} cleaned={} duration_ms={}",
                namespace == null ? "-" : namespace, labelSelector == null ? "-" : labelSelector, cleaned,
                fmtMs(elapsedMs(t0)));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("cleaned", cleaned);
            return out;
        });
    }

    /**
     * Python {@code handle_rebind}: atomically rebinds the temporary session.create key to the real id.
     *
     * <p>Payload: metadata.session_id = temporary key (from), rawdata.to = real id (empty / absent =
     * evict). Idempotency comes from the Lua semantics (noop/overtaken), not from the request_id result
     * cache - replays have no side effects, and a failed cache write can never turn an applied rebind
     * into an error response.
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleRebind(Envelope<Map<String, Object>> env) {
        Metadata metadata = env.metadata();
        String fromSid = orEmpty(metadata.sessionId());
        Object toRaw = rawdataOf(env).get("to");
        String toSid = toRaw != null ? pyStr(toRaw).strip() : "";
        return guarded(env, "rebind", fields("session", fromSid, "request_id", metadata.requestId()),
            () -> orchestrator.rebind(metadata.requestId(), fromSid, toSid));
    }

    /**
     * Python {@code handle_register_pods} (routing mode): registers externally pre-built pods.
     *
     * <p>Payload, all required: {scope_id, pods:[{name, host}]}; port and path are derived from the
     * scope template. Idempotency comes from the declaration table / registration semantics (same name
     * overwrites, already registered is skipped), not from the request_id result cache (same precedent
     * as rebind - replays have no side effects).
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleRegisterPods(Envelope<Map<String, Object>> env) {
        Map<String, Object> rawdata = rawdataOf(env);
        String scopeId = truthy(rawdata.get("scope_id")) ? pyStr(rawdata.get("scope_id")).strip() : "";
        Object pods = rawdata.get("pods");
        return guarded(env, "register_pods",
            fields("scope_id", scopeId.isEmpty() ? "-" : scopeId, "request_id", env.metadata().requestId()),
            () -> rmFacade.registerPods(scopeId, unchecked(pyIterable(pods))));
    }

    /**
     * Python {@code handle_deregister_pods} (routing mode): evicts sessions and deregisters.
     *
     * @param env request envelope
     * @return the result map or an error envelope
     */
    Object handleDeregisterPods(Envelope<Map<String, Object>> env) {
        Map<String, Object> rawdata = rawdataOf(env);
        String scopeId = truthy(rawdata.get("scope_id")) ? pyStr(rawdata.get("scope_id")).strip() : "";
        Object pods = rawdata.get("pods");
        return guarded(env, "deregister_pods",
            fields("scope_id", scopeId.isEmpty() ? "-" : scopeId, "request_id", env.metadata().requestId()),
            () -> rmFacade.deregisterPods(scopeId, unchecked(pyIterable(pods))));
    }

    // -------------------------------------------------------------- failure helpers

    /**
     * Runs a handler body with the Python try/except shape: AgentRuntimeError goes to {@link #fail},
     * connection-level infrastructure errors to {@link #infraFail}; anything else propagates to the
     * dispatcher (framework fallback).
     */
    private Object guarded(Envelope<Map<String, Object>> env, String endpoint, Map<String, Object> logFields,
        Supplier<Object> body) {
        final long t0 = System.nanoTime();
        try {
            return body.get();
        } catch (AgentRuntimeError exc) {
            return fail(env, exc, endpoint, elapsedMs(t0), logFields);
        } catch (DataAccessException exc) {
            if (!isInfraFailure(exc)) {
                throw exc;
            }
            // Infrastructure connection-level exceptions -> 503 STATE_UNAVAILABLE (retry_after=1,
            // retryable); see isInfraFailure for the exact set. Redis script errors (bad Lua) and server-side
            // SQL grammar errors are real bugs that surface as internal 500.
            return infraFail(env, exc, endpoint, elapsedMs(t0), logFields);
        }
    }

    /** Python {@code _error_envelope}: business exception to error envelope. */
    private static ResponseEnvelope errorEnvelope(Envelope<Map<String, Object>> env, AgentRuntimeError exc) {
        return new ResponseEnvelope(env.type(), env.metadata(), new LinkedHashMap<>(), false, exc.code(),
            exc.message(), exc.retryAfter(), Envelope.DEFAULT_VERSION);
    }

    /** Python {@code _fail}: uniform trace of business failures (WARNING with stack) plus error envelope. */
    private static ResponseEnvelope fail(Envelope<Map<String, Object>> env, AgentRuntimeError exc, String endpoint,
        double durationMs, Map<String, Object> logFields) {
        StringBuilder extras = new StringBuilder();
        for (Map.Entry<String, Object> entry : logFields.entrySet()) {
            if (truthy(entry.getValue())) {
                extras.append(' ').append(entry.getKey()).append('=').append(pyStr(entry.getValue()));
            }
        }
        if (LOG.isWarnEnabled()) {
            LOG.warn("{} failed:{} error={} duration_ms={} detail={}",
                endpoint, extras, exc.code(), fmtMs(durationMs), exc.message(), exc);
        }
        return errorEnvelope(env, exc);
    }

    /**
     * Python {@code _infra_fail}: infrastructure connection failure becomes 503 STATE_UNAVAILABLE
     * (retryable) instead of internal 500. Redis/DB jitter is transient; a 500 is semantically not
     * retryable and LBs/clients would give up retries that could succeed.
     */
    private static ResponseEnvelope infraFail(Envelope<Map<String, Object>> env, RuntimeException exc,
        String endpoint, double durationMs, Map<String, Object> logFields) {
        StateUnavailable translated = new StateUnavailable(
            "state backend unavailable: " + pythonInfraName(exc) + ": " + orEmpty(exc.getMessage()), 1, exc);
        return fail(env, translated, endpoint, durationMs, logFields);
    }

    /**
     * Python {@code _INFRA_EXCEPTIONS}: redis-py {@code ConnectionError}/{@code TimeoutError} and SQLAlchemy
     * {@code OperationalError}/{@code InterfaceError}/{@code DisconnectionError} become 503 STATE_UNAVAILABLE.
     * Spring equivalents:
     * <ul>
     *   <li>{@link DataAccessResourceFailureException} (includes {@code CannotGetJdbcConnectionException} and
     *   {@code RedisConnectionFailureException}) and {@link RecoverableDataAccessException}: lost or refused
     *   connections;</li>
     *   <li>{@link TransientDataAccessException} (query/command timeouts, lock and deadlock failures such as SQLite
     *   "database is locked" or MySQL lock wait timeouts, all OperationalError in Python);</li>
     *   <li>any other {@link DataAccessException} caused by a SQLite error whose result code Python's
     *   {@code sqlite3} raises as {@code OperationalError} or {@code InterfaceError}: SQLite "no such table",
     *   "no such column" and syntax errors are {@code SQLITE_ERROR}, which {@code sqlite3} reports as
     *   OperationalError, so they are 503 like in Python (the xerial driver gives them no SQLState, so Spring
     *   surfaces them as {@code UncategorizedSQLException} or {@code BadSqlGrammarException}).</li>
     * </ul>
     * PostgreSQL grammar errors ({@code BadSqlGrammarException} from SQLState 42xxx) stay 500: asyncpg reports
     * them as {@code ProgrammingError}.
     *
     * @param exc Spring data-access exception
     * @return {@code true} when the failure maps to 503 STATE_UNAVAILABLE
     */
    static boolean isInfraFailure(DataAccessException exc) {
        if (exc instanceof DataAccessResourceFailureException || exc instanceof TransientDataAccessException
            || exc instanceof RecoverableDataAccessException) {
            return true;
        }
        return sqliteResultCode(exc).filter(code -> SQLITE_OPERATIONAL_CODES.contains(code)
            || SQLITE_INTERFACE_CODES.contains(code)).isPresent();
    }

    /** Primary SQLite result code of the first {@code org.sqlite.SQLiteException} in the cause chain. */
    private static Optional<Integer> sqliteResultCode(Throwable exc) {
        for (Throwable cur = exc; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            if (cur instanceof SQLException && SQLITE_EXCEPTION_CLASS.equals(cur.getClass().getName())) {
                return Optional.of(((SQLException) cur).getErrorCode() & SQLITE_PRIMARY_CODE_MASK);
            }
        }
        return Optional.empty();
    }

    /**
     * Name of the Python exception class that corresponds to a connection-level Spring exception, so that the
     * {@code error_message} prefix stays the same as the Python service ({@code type(exc).__name__}): redis-py
     * raises {@code ConnectionError} / {@code TimeoutError}, SQLAlchemy raises {@code OperationalError}.
     */
    static String pythonInfraName(RuntimeException exc) {
        if (exc instanceof RedisConnectionFailureException) {
            return "ConnectionError";
        }
        boolean redisOrigin = false;
        for (Throwable cur = exc; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            String name = cur.getClass().getName();
            if (name.startsWith("io.lettuce.") || name.startsWith("org.springframework.data.redis.")
                || name.startsWith("redis.clients.")) {
                redisOrigin = true;
                break;
            }
        }
        if (redisOrigin) {
            return exc instanceof QueryTimeoutException ? "TimeoutError" : "ConnectionError";
        }
        if (sqliteResultCode(exc).filter(SQLITE_INTERFACE_CODES::contains).isPresent()) {
            return "InterfaceError";
        }
        return "OperationalError";
    }

    private Map<String, Object> linkRouteMetadata() {
        // Compatible with existing unit tests / embedders that build a minimal context without link_mtls
        LinkMTLSConfig config = linkMtls.getIfAvailable();
        Map<String, Object> out = new LinkedHashMap<>();
        if (config != null) {
            Map<String, ?> meta = config.routeMetadata();
            if (meta != null) {
                out.putAll(meta);
            }
        }
        return out;
    }

    // -------------------------------------------------------------- idempotency (service primitive)

    /**
     * Result of {@link #acquireIdempotency}; {@code acquired=false} may carry a cached result (replay).
     *
     * @param acquired whether this request owns the request id
     * @param cachedResult first successful result, {@code null} when none
     * @param requestId request id
     * @param window cache window in seconds
     * @since 2026-12-18
     */
    record IdempotencyGuard(boolean acquired, ResponseEnvelope cachedResult, String requestId, int window) {
    }

    private String idemPrefix() {
        // sysctx.namespace("idem") of the SM context: "<sm_key_prefix>:idem"
        String prefix = smState.prefix();
        return prefix == null || prefix.isEmpty() ? "idem" : prefix + ":idem";
    }

    private IdempotencyGuard acquireIdempotency(String requestId, int window) {
        StringRedisTemplate redis = smState.redis();
        Boolean owned = redis.opsForValue()
            .setIfAbsent(idemPrefix() + ":req:" + requestId, "1", Duration.ofSeconds(window));
        if (Boolean.TRUE.equals(owned)) {
            return new IdempotencyGuard(true, null, requestId, window);
        }
        String raw = redis.opsForValue().get(idemPrefix() + ":res:" + requestId);
        ResponseEnvelope cached = null;
        if (raw != null) {
            try {
                cached = ResponseEnvelope.fromDict(JSON.readValue(raw, MAP_TYPE));
            } catch (JsonProcessingException exc) {
                throw new UncheckedIOException(exc);
            }
        }
        return new IdempotencyGuard(false, cached, requestId, window);
    }

    private void storeIdempotentResult(IdempotencyGuard guard, ResponseEnvelope result) {
        String text;
        try {
            text = JSON.writeValueAsString(result.toDict());
        } catch (JsonProcessingException exc) {
            throw new UncheckedIOException(exc);
        }
        smState.redis().opsForValue()
            .set(idemPrefix() + ":res:" + guard.requestId(), text, Duration.ofSeconds(guard.window()));
    }

    // -------------------------------------------------------------- envelope REST adapter

    private ResponseEntity<Object> dispatch(String msgType, Object body,
        Function<Envelope<Map<String, Object>>, Object> handler) {
        String path = SERVICE_PREFIX + "/" + msgType;
        List<Map<String, Object>> errors = new ArrayList<>();
        Map<String, Object> normalized = validateBody(msgType, body, errors);
        if (!errors.isEmpty()) {
            logValidationFailure(path, body, errors);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("detail", errors);
            return ResponseEntity.status(STATUS_UNPROCESSABLE).body(detail);
        }
        Envelope<Map<String, Object>> env;
        try {
            env = Envelope.fromDict(normalized);
        } catch (IllegalArgumentException exc) {
            // Second line of defence (the body model already passed validation, normally unreachable)
            LOG.warn("envelope construction failed: path={} error={}: {}", path, exc.getClass().getSimpleName(),
                exc.getMessage());
            return errorJson("", ErrorCode.VALIDATION, "invalid envelope: " + exc.getMessage());
        }
        ResponseEnvelope response;
        try {
            // The router middleware wraps the handler core (MessageRouter._compose): it sees the business error
            // envelopes and any exception on its way to the dispatch boundary below.
            Envelope<Map<String, Object>> request = env;
            response = pipeline.middleware().apply(pipeline.instanceId(), request,
                () -> normalizeUnary(handler.apply(request), request));
        } catch (FrameworkError exc) {
            LOG.warn("dispatch framework error: type={} request_id={} code={} detail={}",
                env.type(), env.metadata().requestId(), Errors.exceptionCode(exc), exc.message());
            response = errorResponse(env, exc);
        } catch (RuntimeException exc) {
            // Top-level dispatch boundary mirroring the router's "except Exception": unexpected failures
            // become an internal error envelope instead of a container error page.
            LOG.error("dispatch failed: type={} request_id={}", env.type(), env.metadata().requestId(), exc);
            response = errorResponse(env, new FrameworkError(orEmpty(exc.getMessage())));
        }
        int status = response.ok() ? STATUS_OK
            : Errors.httpStatusFor(response.errorCode() == null ? ErrorCode.INTERNAL : response.errorCode());
        return ResponseEntity.status(status).body(response.toDict());
    }

    @SuppressWarnings("unchecked")
    private static ResponseEnvelope normalizeUnary(Object result, Envelope<Map<String, Object>> env) {
        if (result instanceof ResponseEnvelope) {
            return (ResponseEnvelope) result;
        }
        if (result instanceof Map) {
            return new ResponseEnvelope(env.type(), env.metadata(), (Map<String, Object>) result, true, null, null,
                null, Envelope.DEFAULT_VERSION);
        }
        throw new FrameworkError("unary handler must return dict or ResponseEnvelope, got "
            + (result == null ? "NoneType" : result.getClass().getSimpleName()));
    }

    private static ResponseEnvelope errorResponse(Envelope<Map<String, Object>> env, FrameworkError exc) {
        return new ResponseEnvelope(env.type(), env.metadata(), new LinkedHashMap<>(), false,
            Errors.exceptionCode(exc), exc.message(), null, Envelope.DEFAULT_VERSION);
    }

    private static ResponseEntity<Object> errorJson(String msgType, String code, String message) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("request_id", "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", msgType);
        out.put("metadata", metadata);
        out.put("rawdata", new LinkedHashMap<>());
        out.put("ok", false);
        out.put("error_code", code);
        out.put("error_message", message);
        out.put("version", "1");
        return ResponseEntity.status(Errors.httpStatusFor(code)).body(out);
    }

    /**
     * Validates the request body like the FastAPI envelope body model ({@code type: Literal[msg_type]}
     * defaulting to the message type, {@code metadata: MetadataBody}, {@code rawdata: dict},
     * {@code version: str = "1"}) and returns its {@code model_dump()}; errors use the pydantic v2 / FastAPI
     * 422 shape.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateBody(String msgType, Object body, List<Map<String, Object>> errors) {
        if (body == null) {
            errors.add(validationError("missing", List.of("body"), "Field required", null));
            return Map.of();
        }
        if (!(body instanceof Map)) {
            errors.add(validationError("model_attributes_type", List.of("body"),
                "Input should be a valid dictionary or object to extract fields from", body));
            return Map.of();
        }
        Map<String, Object> data = (Map<String, Object>) body;
        Map<String, Object> out = new LinkedHashMap<>();
        Object type = data.getOrDefault("type", msgType);
        if (!msgType.equals(type)) {
            Map<String, Object> err = validationError("literal_error", List.of("body", "type"),
                "Input should be '" + msgType + "'", type);
            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("expected", "'" + msgType + "'");
            err.put("ctx", ctx);
            errors.add(err);
        }
        out.put("type", msgType);
        out.put("metadata", validateMetadata(data, errors));
        if (!data.containsKey("rawdata")) {
            errors.add(validationError("missing", List.of("body", "rawdata"), "Field required", data));
        } else if (!(data.get("rawdata") instanceof Map)) {
            errors.add(validationError("dict_type", List.of("body", "rawdata"),
                "Input should be a valid dictionary", data.get("rawdata")));
        } else {
            out.put("rawdata", new LinkedHashMap<>((Map<String, Object>) data.get("rawdata")));
        }
        Object version = data.getOrDefault("version", "1");
        if (!(version instanceof String)) {
            errors.add(validationError("string_type", List.of("body", "version"), "Input should be a valid string",
                version));
        }
        out.put("version", version);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> validateMetadata(Map<String, Object> data, List<Map<String, Object>> errors) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!data.containsKey("metadata")) {
            errors.add(validationError("missing", List.of("body", "metadata"), "Field required", data));
            return out;
        }
        Object rawMeta = data.get("metadata");
        if (!(rawMeta instanceof Map)) {
            errors.add(validationError("model_attributes_type", List.of("body", "metadata"),
                "Input should be a valid dictionary or object to extract fields from", rawMeta));
            return out;
        }
        Map<String, Object> meta = (Map<String, Object>) rawMeta;
        if (!meta.containsKey("request_id")) {
            errors.add(validationError("missing", List.of("body", "metadata", "request_id"), "Field required",
                meta));
        } else if (!(meta.get("request_id") instanceof String)) {
            errors.add(validationError("string_type", List.of("body", "metadata", "request_id"),
                "Input should be a valid string", meta.get("request_id")));
        }
        out.put("request_id", meta.get("request_id"));
        for (String key : OPTIONAL_METADATA_STRINGS) {
            Object value = meta.get(key);
            if (value != null && !(value instanceof String)) {
                errors.add(validationError("string_type", List.of("body", "metadata", key),
                    "Input should be a valid string", value));
            }
            out.put(key, value);
        }
        out.put("timestamp", validateTimestamp(meta.get("timestamp"), errors));
        Object extra = meta.get("extra");
        if (extra == null && !meta.containsKey("extra")) {
            out.put("extra", new LinkedHashMap<>());
        } else if (extra instanceof Map) {
            out.put("extra", new LinkedHashMap<>((Map<String, Object>) extra));
        } else {
            errors.add(validationError("dict_type", List.of("body", "metadata", "extra"),
                "Input should be a valid dictionary", extra));
        }
        return out;
    }

    private static Double validateTimestamp(Object value, List<Map<String, Object>> errors) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof Boolean) {
            // pydantic lax mode accepts a bool for a float field (True -> 1.0)
            return (Boolean) value ? 1.0 : 0.0;
        }
        if (value instanceof String) {
            String text = ((String) value).strip();
            // Same grammar as the pydantic-core float parser: no Java-only forms (hex, d/f suffixes)
            if (PY_FLOAT.matcher(text).matches()) {
                String lower = text.toLowerCase(Locale.ROOT);
                if (lower.endsWith("nan")) {
                    return Double.NaN;
                }
                if (lower.endsWith("inf") || lower.endsWith("infinity")) {
                    return lower.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
                }
                return Double.valueOf(text);
            }
            errors.add(validationError("float_parsing", List.of("body", "metadata", "timestamp"),
                "Input should be a valid number, unable to parse string as a number", value));
            return null;
        }
        errors.add(validationError("float_type", List.of("body", "metadata", "timestamp"),
            "Input should be a valid number", value));
        return null;
    }

    private static Map<String, Object> validationError(String type, List<String> loc, String msg, Object input) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("type", type);
        err.put("loc", loc);
        err.put("msg", msg);
        err.put("input", input);
        return err;
    }

    @SuppressWarnings("unchecked")
    private static void logValidationFailure(String path, Object body, List<Map<String, Object>> errors) {
        // A rejected envelope never reaches the router: no request summary line, no context tail - this
        // line is the only log evidence of the request. request_id is salvaged from the raw body when
        // possible; only loc/msg summaries are logged (ctx/input may be huge or sensitive).
        String requestId = "";
        if (body instanceof Map && ((Map<String, Object>) body).get("metadata") instanceof Map) {
            Object rid = ((Map<String, Object>) ((Map<String, Object>) body).get("metadata")).get("request_id");
            requestId = truthy(rid) ? pyStr(rid) : "";
        }
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> err : errors.subList(0, Math.min(3, errors.size()))) {
            List<String> loc = new ArrayList<>();
            for (Object item : (List<Object>) err.get("loc")) {
                loc.add(String.valueOf(item));
            }
            parts.add(String.join(".", loc) + ": " + err.getOrDefault("msg", "?"));
        }
        String summary = parts.isEmpty() ? "no details" : String.join("; ", parts);
        if (errors.size() > 3) {
            summary += " (+" + (errors.size() - 3) + " more)";
        }
        LOG.warn("request validation failed: path={} request_id={} detail={}", path,
            requestId.isEmpty() ? "-" : requestId, summary);
    }

    // -------------------------------------------------------------- small helpers

    private static Map<String, Object> rawdataOf(Envelope<Map<String, Object>> env) {
        return env.rawdata() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(env.rawdata());
    }

    private static Map<String, Object> fields(Object... keyValues) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            out.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return out;
    }

    /** Python truthiness of a JSON value. */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof Number) {
            return ((Number) value).doubleValue() != 0.0;
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length() > 0;
        }
        if (value instanceof Collection) {
            return !((Collection<?>) value).isEmpty();
        }
        if (value instanceof Map) {
            return !((Map<?, ?>) value).isEmpty();
        }
        return true;
    }

    /** Python {@code str()} of a JSON scalar (booleans as True/False). */
    private static String pyStr(Object value) {
        if (value instanceof Boolean) {
            return (Boolean) value ? "True" : "False";
        }
        return String.valueOf(value);
    }

    /** Python {@code len(value or [])}. */
    private static int sizeOf(Object value) {
        if (value instanceof Collection) {
            return ((Collection<?>) value).size();
        }
        if (value instanceof Map) {
            return ((Map<?, ?>) value).size();
        }
        if (value instanceof CharSequence) {
            return ((CharSequence) value).length();
        }
        return 0;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }

    private static double elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / NANOS_PER_MILLI;
    }

    private static String fmtMs(double millis) {
        return String.format(Locale.ROOT, "%.1f", millis);
    }

    /**
     * Python iteration of {@code pods or []} inside the RM: {@code null} and falsy scalars mean "no pods"
     * (an empty list), a list is used as is, a dict iterates its keys and a string its characters; any other
     * scalar is not iterable ({@code TypeError}, rendered as an internal error by the dispatcher).
     *
     * <p>Python passes the raw value to the RM, which validates the deploy mode and scope_id before it
     * iterates {@code pods}; so for a non-iterable scalar the returned list only fails when it is first
     * accessed, keeping those earlier 400 VALIDATION answers ahead of the TypeError.
     */
    static List<Object> pyIterable(Object value) {
        try {
            return eagerPyIterable(value);
        } catch (IllegalArgumentException exc) {
            return new NotIterable(exc.getMessage());
        }
    }

    private static List<Object> eagerPyIterable(Object value) {
        if (value == null || (value instanceof Boolean && !(Boolean) value)
            || (value instanceof Number && ((Number) value).doubleValue() == 0.0)) {
            return new ArrayList<>();
        }
        if (value instanceof Collection) {
            return new ArrayList<>((Collection<?>) value);
        }
        if (value instanceof Map) {
            return new ArrayList<>(((Map<?, ?>) value).keySet());
        }
        if (value instanceof CharSequence) {
            List<Object> chars = new ArrayList<>();
            ((CharSequence) value).codePoints().forEach(cp -> chars.add(new String(Character.toChars(cp))));
            return chars;
        }
        String typeName = value instanceof Boolean ? "bool"
            : value instanceof Double || value instanceof Float ? "float" : "int";
        throw new IllegalArgumentException("'" + typeName + "' object is not iterable");
    }

    /**
     * Port of the Python {@code TypeError} raised when iterating a non-iterable JSON scalar: every access
     * fails with the Python message.
     *
     * @since 2026-12-18
     */
    private static final class NotIterable extends AbstractList<Object> {
        private final String message;

        NotIterable(String message) {
            this.message = message;
        }

        @Override
        public Object get(int index) {
            throw new IllegalArgumentException(message);
        }

        @Override
        public int size() {
            throw new IllegalArgumentException(message);
        }

        @Override
        public Iterator<Object> iterator() {
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Passes a free-form JSON value through to a typed RM parameter unchanged (Python passes
     * {@code rawdata.get("pods")} as is and the RM validates it).
     */
    @SuppressWarnings("unchecked")
    private static <T> T unchecked(Object value) {
        return (T) value;
    }
}
