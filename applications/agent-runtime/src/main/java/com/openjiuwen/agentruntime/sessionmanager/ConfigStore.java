/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.sessionmanager;

import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.CONFIG_SYNC_LOCK_TTL;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.CONFIG_SYNC_MAX_HOLD_SEC;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.CONTAINER_TABLE;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.ROUTING_SCOPE_TABLE;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.TEMPLATE_TABLE;
import static com.openjiuwen.agentruntime.sessionmanager.ConfigStoreModule.TENANT_ID;

import com.openjiuwen.agentruntime.ConfigNotFound;
import com.openjiuwen.agentruntime.ConfigSyncBusy;
import com.openjiuwen.agentruntime.Containers;
import com.openjiuwen.agentruntime.InvalidParams;
import com.openjiuwen.agentruntime.SpecFields;
import com.openjiuwen.runtime.foundation.configcontract.PyCompat;
import com.openjiuwen.runtime.foundation.db.DbHandler;
import com.openjiuwen.runtime.foundation.db.SQLAlchemyHandler;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/session_manager/config_store.py {@code ConfigStore}.
 *
 * <p>DB access of template / routing_scope + routing snapshot + config_sync orchestration.
 *
 * <ul>
 *   <li>{@link #resolve}: routing resolution of the route hot path. Reads the single-key Redis snapshot
 *   {@code routing:snapshot} (scopes + templates as full JSON) and evaluates first-fit in process by
 *   (index ASC, scope_id ASC); a missing/corrupt snapshot is rebuilt from the DB.</li>
 *   <li>{@link #configSync}: full push entry of the Claw Manager (scenario M). Snapshot-style replacement with the
 *   three-part {@code {containers, templates, scopes}} contract (wire exclusive; legacy inline payloads give 400;
 *   the old kind/op incremental protocol is retired). Orchestration inside the lock: validate, sunset
 *   intermediate-state check (before writing the DB, so a rejection has zero side effects), write DB, rebuild
 *   snapshot, push RM pool parameters per scope (<b>always with pod_spec</b>: min_idle warm-up of scopes without
 *   requests depends on it), class-A soft removal of old-version pods, push min_idle=0 for deleted scopes so they
 *   drain naturally. The whole run holds {@code lock:config_sync} (busy gives 409 CONFIG_SYNC_BUSY).</li>
 *   <li>{@link #configRefresh}: forced refresh (scenario M-R, no payload). Changes no config; every live scope's
 *   existing pods sunset gracefully and are rebuilt from the stored config. Shares the lock with config_sync; per
 *   scope three steps: generation +1 (RM scope:config generation, the only HINCRBY write point), re-push pool
 *   parameters + pod_spec (unchanged values), full soft removal of the candidate set.</li>
 * </ul>
 *
 * <p>Red line: a failed DB write aborts immediately; the snapshot must not be SET and nothing may be pushed
 * (protects the last-known-good state).
 *
 * <p>Instances own a small watchdog executor; call {@link #close()} on shutdown.
 */
public class ConfigStore implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ConfigStore.class);
    private static final int TEMPLATE_LIST_LIMIT = 10_000;
    private static final int SCOPE_LIST_LIMIT = 100_000;
    private static final int DEFAULT_TEMPLATE_SUMMARY_LIMIT = 200;
    private static final long WATCHDOG_TEARDOWN_WAIT_MS = 5_000L;
    private static final int WATCHDOG_MAX_THREADS = 4;

    static {
        // Python container_spec.py installs the InvalidParams error factory on import.
        Containers.installErrorFactory();
    }

    /** Session manager state (Python attribute {@code state}). */
    private final SessionState state;
    private final DbHandler db;
    private final PoolConfigPush push;
    private final KnownRmScopes knownRmScopes;
    private final GenerationBump bumpGeneration;
    private final SunsetPendingPods sunsetPending;
    private final DeclaredPods declaredPods;
    private final DropDeclared dropDeclared;
    private final Clock clock;
    private final int lockTtl;
    private final ThreadPoolExecutor watchdogExecutor;

    // In-process snapshot memo: an equal raw string reuses the parsed object (zero JSON parsing on the hot path).
    private volatile SnapshotMemo snapshotMemo;

    private record SnapshotMemo(String raw, RoutingSnapshot snapshot) {
    }

    /**
     * Creates a config store without RM callbacks.
     *
     * @param db shared DB handler
     * @param smState session manager state
     */
    public ConfigStore(DbHandler db, SessionState smState) {
        this(db, smState, new Callbacks(null, null, null, null, null, null), Clock.systemUTC());
    }

    /**
     * Creates a config store.
     *
     * @param db shared DB handler
     * @param smState session manager state
     * @param callbacks RM callbacks (any may be null)
     */
    public ConfigStore(DbHandler db, SessionState smState, Callbacks callbacks) {
        this(db, smState, callbacks, Clock.systemUTC());
    }

    /**
     * Creates a config store with an explicit clock.
     *
     * @param db shared DB handler
     * @param smState session manager state
     * @param callbacks RM callbacks (any may be null)
     * @param clock clock for timestamps
     */
    public ConfigStore(DbHandler db, SessionState smState, Callbacks callbacks, Clock clock) {
        this(db, smState, callbacks, clock, CONFIG_SYNC_LOCK_TTL);
    }

    /**
     * Creates a config store with an explicit serialization-lock baseline TTL (Python tests monkeypatch the module
     * constant {@code CONFIG_SYNC_LOCK_TTL}; Java injects it here instead).
     *
     * @param db shared DB handler
     * @param smState session manager state
     * @param callbacks RM callbacks (any may be null)
     * @param clock clock for timestamps
     * @param lockTtl baseline TTL of {@code lock:config_sync} in seconds
     */
    ConfigStore(DbHandler db, SessionState smState, Callbacks callbacks, Clock clock, int lockTtl) {
        this.lockTtl = lockTtl;
        this.db = Objects.requireNonNull(db, "db");
        this.state = Objects.requireNonNull(smState, "smState");
        Callbacks cb = callbacks == null ? new Callbacks(null, null, null, null, null, null) : callbacks;
        this.push = cb.pushPoolConfig();
        this.knownRmScopes = cb.knownRmScopes();
        this.bumpGeneration = cb.bumpGeneration();
        this.sunsetPending = cb.sunsetPendingPods();
        this.declaredPods = cb.declaredPods();
        this.dropDeclared = cb.dropDeclared();
        this.clock = Objects.requireNonNull(clock, "clock");
        this.watchdogExecutor = new ThreadPoolExecutor(1, WATCHDOG_MAX_THREADS, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(WATCHDOG_MAX_THREADS),
                new NamedDaemonThreadFactory("config-sync-lock-watchdog"));
        this.watchdogExecutor.allowCoreThreadTimeOut(true);
    }

    /**
     * RM callbacks of the config store (Python keyword arguments of {@code ConfigStore.__init__}).
     *
     * @param pushPoolConfig {@code rm_facade.update_pool_config}
     * @param knownRmScopes {@code rm_facade.known_scope_ids}
     * @param bumpGeneration {@code rm_facade.bump_generation}
     * @param sunsetPendingPods {@code rm_facade.sunset_pending_pods}
     * @param declaredPods {@code rm_facade.declared_pods}
     * @param dropDeclared {@code rm_facade.drop_declared}
     */
    public record Callbacks(
            PoolConfigPush pushPoolConfig,
            KnownRmScopes knownRmScopes,
            GenerationBump bumpGeneration,
            SunsetPendingPods sunsetPendingPods,
            DeclaredPods declaredPods,
            DropDeclared dropDeclared) {
    }

    /**
     * Session manager state used by this store.
     *
     * @return state
     */
    public SessionState state() {
        return state;
    }

    /**
     * Stops the lock watchdog executor.
     */
    @Override
    public void close() {
        watchdogExecutor.shutdownNow();
    }

    // -------------------------------------------------------------- read path

    /**
     * Single template hydration (broken references / legacy rows give empty; the logs tell them apart).
     *
     * @param templateId template id
     * @return template or empty
     */
    public Optional<Template> getTemplate(String templateId) {
        Optional<Map<String, Object>> row = db.get(TEMPLATE_TABLE, Map.of("template_id", templateId));
        if (row.isEmpty()) {
            return Optional.empty();
        }
        return ConfigStoreModule.templateFromRow(row.get(), allContainers());
    }

    /**
     * Diagnostic read-only template summaries (HLD field names; kubeconfig and other sensitive columns are
     * redacted by the /visualization layer).
     *
     * @param limit maximum rows
     * @return summaries
     */
    public List<Map<String, Object>> listTemplates(int limit) {
        List<Map<String, Object>> rows = db.listRecords(TEMPLATE_TABLE, null, limit, 0);
        Map<String, Map<String, Object>> containers = allContainers();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Optional<Template> parsed = ConfigStoreModule.templateFromRow(r, containers);
            if (parsed.isEmpty()) {
                continue;
            }
            Template t = parsed.get();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("template_id", t.templateId());
            item.put("agent_image", t.agentImage());
            item.put("namespace", t.namespace());
            item.put("scope_concurrency", t.scopeConcurrency());
            item.put("session_ttl", t.sessionTtl());
            item.put("pod_concurrency", t.podConcurrency());
            item.put("max_pods", t.maxPods());
            item.put("min_idle_pods", t.minIdlePods());
            item.put("pod_ttl", t.podTtl());
            item.put("kubeconfig", t.kubeconfig());
            out.add(item);
        }
        return out;
    }

    /**
     * Template summaries with the default limit (200).
     *
     * @return summaries
     */
    public List<Map<String, Object>> listTemplates() {
        return listTemplates(DEFAULT_TEMPLATE_SUMMARY_LIMIT);
    }

    /**
     * All scope definitions (snapshot rebuild / visualization; corrupt rows skipped).
     *
     * @param limit maximum rows
     * @return scopes
     */
    public List<RoutingScopeDef> listScopes(int limit) {
        List<Map<String, Object>> rows = db.listRecords(ROUTING_SCOPE_TABLE, null, limit, 0);
        List<RoutingScopeDef> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            ConfigStoreModule.scopeFromRow(r).ifPresent(out::add);
        }
        return out;
    }

    /**
     * All scope definitions with the default limit (100000).
     *
     * @return scopes
     */
    public List<RoutingScopeDef> listScopes() {
        return listScopes(SCOPE_LIST_LIMIT);
    }

    /**
     * (user_id, group_id, bot_id) to (scope_id, Template).
     *
     * <p>Evaluates the single-key snapshot (index ascending, first-fit); no match gives ConfigNotFound (503).
     *
     * @param userId user id or null
     * @param groupId group id
     * @param botId bot id
     * @return entry of scope id and template
     * @throws ConfigNotFound when no scope matches
     */
    public Map.Entry<String, Template> resolve(String userId, String groupId, String botId) {
        RoutingSnapshot snapshot = loadSnapshot();
        Optional<RoutingScopeDef> matched = Routing.matchScope(snapshot, userId, groupId, botId);
        if (matched.isEmpty()) {
            LOG.warn("resolve no matching scope: user_id={} group_id={} bot_id={} scopes={}",
                    PyCompat.repr(userId), PyCompat.repr(groupId), PyCompat.repr(botId), snapshot.scopes().size());
            throw new ConfigNotFound("no routing scope matches (user_id=" + PyCompat.repr(userId)
                    + ", group_id=" + PyCompat.repr(groupId) + ", bot_id=" + PyCompat.repr(botId) + ")");
        }
        RoutingScopeDef scope = matched.get();
        LOG.debug("resolve matched: scope={} template={} index={}",
                scope.scopeId(), scope.templateId(), scope.index());
        return Map.entry(scope.scopeId(), snapshot.templates().get(scope.templateId()));
    }

    /**
     * Looks up a scope in the snapshot: (scope definition, its template).
     *
     * <p>Scope affinity hold (2026-09-scope-affinity-hold) uses it in the route hold branch to read the bound
     * scope's session_ttl; when the scope was deleted or its template is missing the corresponding item is null and
     * the caller falls back to the session_ttl kept in the binding hash. Not a match: expires_at is not checked
     * (the hold does not recompute rules; the sunset bound is the RM drain window).
     *
     * @param scopeId scope id
     * @return entry whose key (scope) and value (template) may each be null
     */
    public Map.Entry<RoutingScopeDef, Template> scopeTemplate(String scopeId) {
        RoutingSnapshot snapshot = loadSnapshot();
        for (RoutingScopeDef scope : snapshot.scopes()) {
            if (scope.scopeId().equals(scopeId)) {
                return new AbstractMap.SimpleImmutableEntry<>(scope, snapshot.templates().get(scope.templateId()));
            }
        }
        return new AbstractMap.SimpleImmutableEntry<>(null, null);
    }

    // -------------------------------------------------------------- routing snapshot

    /**
     * Reads the snapshot: memo hit returns directly; missing/corrupt rebuilds from the DB (cold-start self-heal).
     */
    private RoutingSnapshot loadSnapshot() {
        String raw = state.routingSnapshotRaw();
        if (raw != null && !raw.isEmpty()) {
            SnapshotMemo memo = snapshotMemo;
            if (memo != null && raw.equals(memo.raw())) {
                return memo.snapshot();
            }
            try {
                RoutingSnapshot snapshot = Routing.snapshotFromJson(raw);
                snapshotMemo = new SnapshotMemo(raw, snapshot);
                return snapshot;
            } catch (IllegalArgumentException exc) {
                LOG.warn("routing snapshot corrupt, rebuilding from db", exc);
            }
        }
        return rebuildSnapshot();
    }

    /**
     * DB to snapshot to atomic SET (the only write point, used by config_sync and the cold-start rebuild).
     *
     * @return the new snapshot
     */
    public RoutingSnapshot rebuildSnapshot() {
        List<Template> templates = allTemplates(null);
        List<RoutingScopeDef> scopes = listScopes();
        RoutingSnapshot snapshot = Routing.buildSnapshot(scopes, templates, clock.instant().getEpochSecond());
        String text = Routing.snapshotToJson(snapshot);
        state.writeRoutingSnapshot(text);
        snapshotMemo = new SnapshotMemo(text, snapshot);
        LOG.info("routing snapshot rebuilt: templates={} scopes={} ver={}",
                snapshot.templates().size(), snapshot.scopes().size(), snapshot.ver());
        // Effective policy parameters per template: reconciling "config page vs runtime" (e.g. the effective pc)
        // only needs this line, no reverse inference from max_followers and other indirect evidence.
        for (Map.Entry<String, Template> e : new TreeMap<>(snapshot.templates()).entrySet()) {
            Template tpl = e.getValue();
            LOG.info("snapshot template: id={} sc={} pc={} min_idle={} session_ttl={}s pod_ttl={}s max_pods={}",
                    e.getKey(), tpl.scopeConcurrency(), tpl.podConcurrency(), tpl.minIdlePods(),
                    tpl.sessionTtl(), tpl.podTtl(), tpl.maxPods());
        }
        return snapshot;
    }

    /**
     * Unconditional rebuild at startup (removes the cold-start window of the first route after lifespan).
     *
     * @return the snapshot
     */
    public RoutingSnapshot ensureSnapshot() {
        return rebuildSnapshot();
    }

    /**
     * Diagnostic read-only view (/visualization): the effective snapshot (a missing one triggers a rebuild).
     *
     * @return the snapshot
     */
    public RoutingSnapshot routingSnapshotView() {
        return loadSnapshot();
    }

    // -------------------------------------------------------------- config_sync

    /**
     * Handles one full config push (scenario M).
     *
     * @param payload three-part payload {@code {containers, templates, scopes}}
     * @return statistics plus affected_scopes
     * @throws InvalidParams on validation failures (400)
     * @throws ConfigSyncBusy when another sync/refresh holds the lock or sunset pods are pending (409)
     */
    public Map<String, Object> configSync(Object payload) {
        ParsedSync parsed = parsePayload(payload);
        return serialized("config_sync", () -> configSyncLocked(parsed));
    }

    /**
     * Forced refresh (scenario M-R, no payload): graceful sunset of every scope's existing pods plus rebuild from
     * the stored config.
     *
     * <p>Writes no DB rows, leaves the routing snapshot and config values untouched; the effect is generation +1
     * per scope (old pods leave the candidate set immediately, existing session affinity is kept; empty pods turn
     * idle and are reclaimed after pod_ttl, autoscale rebuilds min_idle per scope from the cached pod_spec). Shares
     * {@code lock:config_sync} with config_sync (busy gives 409 CONFIG_SYNC_BUSY). Not idempotent but convergent:
     * every call is one full sunset/rebuild round, do not retry automatically after success.
     *
     * @param rawdata request payload; must be empty
     * @return refresh statistics
     */
    public Map<String, Object> configRefresh(Map<String, Object> rawdata) {
        if (rawdata != null && !rawdata.isEmpty()) {
            throw new InvalidParams("config_refresh takes no payload; send config via config_sync");
        }
        if (bumpGeneration == null) {
            throw new IllegalStateException("config_refresh requires the bump_generation callback");
        }
        return serialized("config_refresh", () -> configRefreshLocked(null));
    }

    /**
     * Forced refresh without payload.
     *
     * @return refresh statistics
     */
    public Map<String, Object> configRefresh() {
        return configRefresh(null);
    }

    /**
     * Graceful sunset/rebuild filtered by template (used by the periodic refresh scheduler; not exposed over HTTP).
     *
     * <p>Only bumps / soft-removes the scopes whose template is {@code templateId}; other templates are not
     * affected. Shares {@code lock:config_sync} with config_refresh / config_sync.
     *
     * @param templateId template id
     * @return refresh statistics including template_id
     */
    public Map<String, Object> configRefreshTemplate(String templateId) {
        String tid = templateId == null ? "" : templateId.strip();
        if (tid.isEmpty()) {
            throw new InvalidParams("config_refresh_template requires template_id");
        }
        if (bumpGeneration == null) {
            throw new IllegalStateException("config_refresh_template requires the bump_generation callback");
        }
        return serialized("config_refresh", () -> configRefreshLocked(tid));
    }

    /**
     * Serialization lock shared by config_sync / config_refresh plus watchdog renewal.
     *
     * <p>The 60s baseline TTL only covers the normal case; the work inside the lock includes the sunset check (one
     * round-trip per affected scope per pod), full DB reads/writes and per-scope pushes, and can exceed the
     * baseline with many scopes/pods. An expired lock lets several replicas in at once (interleaved DB writes; GC
     * may delete container rows the other side just wrote, leaving dangling templates). The watchdog renews every
     * {@code TTL/3} up to {@code CONFIG_SYNC_MAX_HOLD_SEC} (keeps a runaway sync from becoming a permanent lock); a
     * token mismatch on renewal (lock lost) logs ERROR and stops renewing, the batch still runs to the end. The
     * token is a UUID: second-level timestamps collide for concurrent calls in the same second and the
     * compare-and-delete would then delete someone else's lock.
     */
    private <T> T serialized(String label, Supplier<T> body) {
        String key = state.k().lockConfigSync();
        String token = label + "-" + UUID.randomUUID().toString().replace("-", "");
        if (!state.tryLock(key, lockTtl, token)) {
            throw new ConfigSyncBusy("a previous " + label + " is still in progress");
        }
        CountDownLatch watchdogDone = new CountDownLatch(1);
        Future<?> watchdog = startWatchdog(key, token, watchdogDone);
        try {
            return body.get();
        } finally {
            if (watchdog != null) {
                watchdog.cancel(true);
                try {
                    if (!watchdogDone.await(WATCHDOG_TEARDOWN_WAIT_MS, TimeUnit.MILLISECONDS)) {
                        LOG.warn("lock watchdog teardown failed: watchdog did not stop in time");
                    }
                } catch (InterruptedException exc) {
                    Thread.currentThread().interrupt();
                    LOG.warn("lock watchdog teardown failed", exc);
                }
            }
            try {
                state.unlock(key, token);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": an unlock failure must not turn success into 500 nor hide the
                // original exception.
                LOG.error("config sync lock unlock failed: key={}", key, exc);
            }
        }
    }

    private Future<?> startWatchdog(String key, String token, CountDownLatch done) {
        try {
            return watchdogExecutor.submit(() -> {
                try {
                    lockWatchdog(key, token);
                } finally {
                    done.countDown();
                }
            });
        } catch (RejectedExecutionException exc) {
            done.countDown();
            LOG.error("config sync lock watchdog could not start: serialization relies on the baseline TTL", exc);
            return null;
        }
    }

    /**
     * Periodically renews the serialization lock (holder only; any failure is only logged, never thrown into the
     * main flow).
     */
    private void lockWatchdog(String key, String token) {
        long periodMs = Math.max(1, lockTtl / 3) * 1000L;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CONFIG_SYNC_MAX_HOLD_SEC);
        while (System.nanoTime() - deadline < 0) {
            try {
                Thread.sleep(periodMs);
            } catch (InterruptedException exc) {
                // Cancelled by the lock owner (Python CancelledError).
                Thread.currentThread().interrupt();
                return;
            }
            try {
                if (!state.refreshLock(key, lockTtl, token)) {
                    LOG.error("config sync lock lost (token mismatch or expired before renewal): serialization no "
                            + "longer guaranteed for the running batch");
                    return;
                }
            } catch (RuntimeException exc) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                // Mirrors Python "except Exception": a single failed renewal is retried on the next period.
                LOG.error("config sync lock renewal failed", exc);
            }
        }
        LOG.error("config sync lock hold exceeded {}s, watchdog stops renewing", CONFIG_SYNC_MAX_HOLD_SEC);
    }

    /**
     * Validation outside the lock (pure CPU, deterministic 400, zero DB side effects).
     *
     * <p>Only the three-part contract is accepted (wire exclusive since 2026-08-31: legacy inline payloads give
     * 400, so there is no "which shape to send" ambiguity; DB legacy rows are still read-compatible, see
     * templateFromRow). Every template must use the reference shape (missing main_container_id / reference keys
     * mixed with inline container keys give 400, guarding against a half-migrated push taking effect silently).
     *
     * @param payload request payload
     * @return parsed sync
     */
    static ParsedSync parsePayload(Object payload) {
        if (!(payload instanceof Map)) {
            throw new InvalidParams("config_sync payload must be an object");
        }
        Map<?, ?> body = (Map<?, ?>) payload;
        if (body.containsKey("kind") || body.containsKey("op")) {
            throw new InvalidParams("legacy kind/op payload no longer supported; send {containers: [...], "
                    + "templates: [...], scopes: [...]} full snapshot");
        }
        if (!body.containsKey("containers")) {
            throw new InvalidParams("config_sync requires the three-part contract {containers, templates, scopes}; "
                    + "legacy inline templates are no longer accepted");
        }
        Object templatesRaw = body.get("templates");
        Object scopesRaw = body.get("scopes");
        if (!(templatesRaw instanceof List) || !(scopesRaw instanceof List)) {
            throw new InvalidParams("templates and scopes must both be lists");
        }
        Object containersRaw = body.get("containers");

        // ---- Phase 1: shallow scan of templates (collect references), no construction.
        // Leftover defence (2026-09-drop-enabled-fields): a template with enabled=false is treated as absent; the
        // correct way to "turn off" is removing it from the payload, ignoring it silently would reopen admission of
        // stored disabled configs after an upgrade. Its references are still collected (its containers do not
        // become unreferenced), only phase 3 skips construction: a scope referencing it gets the pointed 400
        // "reference not in this batch's template set". A leftover enabled=true key is ignored with unknown keys.
        Set<String> droppedTemplates = new TreeSet<>();
        Map<String, String> mainRefs = new LinkedHashMap<>();
        Map<String, List<Object>> sidecarRefs = new LinkedHashMap<>();
        Map<String, List<String>> initRefs = new LinkedHashMap<>();
        for (Object rawItem : (List<?>) templatesRaw) {
            if (!(rawItem instanceof Map)) {
                throw new InvalidParams("template item must be an object");
            }
            Map<?, ?> item = (Map<?, ?>) rawItem;
            String tid = PyCompat.str(PyCompat.or(item.get("template_id"), ""));
            if (tid.isEmpty()) {
                throw new InvalidParams("template item missing template_id");
            }
            if (Boolean.FALSE.equals(item.get("enabled"))) {
                droppedTemplates.add(tid);
            }
            Object mainCid = item.get("main_container_id");
            if (!(mainCid instanceof String) || PyCompat.isBlank((String) mainCid)) {
                throw new InvalidParams("template " + PyCompat.repr(tid) + " requires a non-empty main_container_id "
                        + "referencing an entry in the containers section");
            }
            mainRefs.put(tid, (String) mainCid);
            sidecarRefs.put(tid, pyList(PyCompat.or(item.get("sidecar_container_ids"), List.of())));
            Object initSide = PyCompat.or(item.get("init_sidecar_container_ids"), List.of());
            if (!(initSide instanceof List) || ((List<?>) initSide).stream().anyMatch(c -> !(c instanceof String))) {
                throw new InvalidParams("template " + PyCompat.repr(tid) + " init_sidecar_container_ids must be a "
                        + "list of container ids, got " + PyCompat.repr(initSide));
            }
            List<String> initList = new ArrayList<>();
            for (Object cid : (List<?>) initSide) {
                initList.add((String) cid);
            }
            if (new HashSet<>(initList).size() != initList.size()) {
                throw new InvalidParams("template " + PyCompat.repr(tid) + " init_sidecar_container_ids has "
                        + "duplicates: " + PyCompat.repr(initList));
            }
            List<String> unbound = new ArrayList<>();
            for (String cid : initList) {
                if (!sidecarRefs.get(tid).contains(cid)) {
                    unbound.add(cid);
                }
            }
            if (!unbound.isEmpty()) {
                throw new InvalidParams("template " + PyCompat.repr(tid) + " init_sidecar_container_ids entries "
                        + PyCompat.repr(unbound) + " must also be listed in sidecar_container_ids (initContainer "
                        + "marks a deployment position of a bound sidecar)");
            }
            initRefs.put(tid, initList);
        }
        if (!droppedTemplates.isEmpty()) {
            LOG.warn("config_sync: templates with enabled=false treated as absent (field removed 2026-09, disable = "
                    + "remove from payload): {}", PyCompat.repr(new ArrayList<>(droppedTemplates)));
        }

        // ---- Phase 2: validate containers one by one by role (role = reference position; unreferenced or dual
        //      role gives 400).
        Set<Object> mainIds = new LinkedHashSet<>(mainRefs.values());
        Set<Object> sidecarIds = new LinkedHashSet<>();
        for (List<Object> refs : sidecarRefs.values()) {
            sidecarIds.addAll(refs);
        }
        Set<Object> dualSet = new LinkedHashSet<>(mainIds);
        dualSet.retainAll(sidecarIds);
        if (!dualSet.isEmpty()) {
            throw new InvalidParams("containers cannot be both main and sidecar referenced: "
                    + PyCompat.repr(PyCompat.sortedStrings(dualSet)));
        }
        Set<Object> referenced = new LinkedHashSet<>(mainIds);
        referenced.addAll(sidecarIds);
        Map<String, Map<String, Object>> containerSpecs = new LinkedHashMap<>();
        Map<String, Map<String, Object>> containerRows = new LinkedHashMap<>();
        if (!(containersRaw instanceof List)) {
            throw new InvalidParams("containers must be a list");
        }
        List<?> containerItems = (List<?>) containersRaw;
        for (int i = 0; i < containerItems.size(); i++) {
            String where = "containers[" + i + "]";
            Object rawItem = containerItems.get(i);
            if (!(rawItem instanceof Map)) {
                throw new InvalidParams(where + " must be an object");
            }
            Object cid = ((Map<?, ?>) rawItem).get("container_id");
            String role = mainIds.contains(cid) ? Containers.MAIN_ROLE : Containers.SIDECAR_ROLE;
            if (!referenced.contains(cid)) {
                throw new InvalidParams(where + ".container_id " + PyCompat.repr(cid) + " is not referenced by any "
                        + "template (full-sync semantics: unreferenced config)");
            }
            if (containerSpecs.containsKey(cid)) {
                throw new InvalidParams("duplicate container_id " + PyCompat.repr(cid));
            }
            // parse_container_spec rejects a non-string container_id before it is used as a key.
            Map<String, Object> spec = ContainerSpec.parseContainerSpec(rawItem, where, role);
            String cidKey = (String) cid;
            containerSpecs.put(cidKey, spec);
            containerRows.put(cidKey, ContainerSpec.containerRowFromSpec(spec));
        }
        Set<Object> missingSet = new LinkedHashSet<>(referenced);
        missingSet.removeAll(containerSpecs.keySet());
        if (!missingSet.isEmpty()) {
            throw new InvalidParams("templates reference containers not present in the payload: "
                    + PyCompat.repr(PyCompat.sortedStrings(missingSet)));
        }

        // ---- Phase 3: construct templates (enabled=false items are not constructed, so scopes referencing them
        //      give 400).
        Map<String, TemplateSync> templatesIn = new LinkedHashMap<>();
        for (Object rawItem : (List<?>) templatesRaw) {
            @SuppressWarnings("unchecked")
            Map<String, Object> item = (Map<String, Object>) rawItem;
            String tid = PyCompat.str(PyCompat.or(item.get("template_id"), ""));
            if (droppedTemplates.contains(tid)) {
                continue;
            }
            if (templatesIn.containsKey(tid)) {
                throw new InvalidParams("duplicate template_id " + PyCompat.repr(tid));
            }
            ConfigStoreModule.SplitTemplate split =
                    ConfigStoreModule.templateFromSplitPayload(tid, item, containerSpecs);
            List<String> sidecars = new ArrayList<>();
            for (Object cid : sidecarRefs.get(tid)) {
                sidecars.add(PyCompat.str(cid));
            }
            List<String> inits = initRefs.get(tid);
            templatesIn.put(tid, new TemplateSync(
                    split.template(),
                    mainRefs.get(tid),
                    sidecars.isEmpty() ? null : List.copyOf(sidecars),
                    ContainerSpec.volumesToColumn(split.volumes()),
                    inits.isEmpty() ? null : List.copyOf(inits)));
        }

        Map<String, RoutingScopeDef> scopesIn = new LinkedHashMap<>();
        List<String> droppedScopes = new ArrayList<>();
        for (Object rawItem : (List<?>) scopesRaw) {
            Optional<RoutingScopeDef> parsedScope = Routing.parseScope(rawItem, templatesIn.keySet());
            if (parsedScope.isEmpty()) {
                // Leftover defence (2026-09-drop-enabled-fields): an enabled=false scope is treated as absent =
                // the sender deleted it, which leads to the graceful sunset of fan-out step 3.
                Object sid = rawItem instanceof Map ? ((Map<?, ?>) rawItem).get("scope_id") : null;
                droppedScopes.add(PyCompat.str(PyCompat.or(sid, "?")));
                continue;
            }
            RoutingScopeDef scope = parsedScope.get();
            if (scopesIn.containsKey(scope.scopeId())) {
                throw new InvalidParams("duplicate scope_id " + PyCompat.repr(scope.scopeId()));
            }
            scopesIn.put(scope.scopeId(), scope);
        }
        if (!droppedScopes.isEmpty()) {
            LOG.warn("config_sync: scopes with enabled=false treated as absent (field removed 2026-09, disable = "
                    + "remove from payload): {}", PyCompat.repr(droppedScopes));
        }

        boolean wildcard = Routing.hasWildcardScope(scopesIn.values());
        if (!wildcard) {
            LOG.warn("config_sync payload has NO wildcard scope (empty routing_rules); unmatched requests will get "
                    + "CONFIG_NOT_FOUND");
        }
        return new ParsedSync(templatesIn, containerSpecs, containerRows, scopesIn, wildcard);
    }

    private Map<String, Object> configSyncLocked(ParsedSync parsed) {
        Map<String, Template> templatesIn = new LinkedHashMap<>();
        for (Map.Entry<String, TemplateSync> e : parsed.templates().entrySet()) {
            templatesIn.put(e.getKey(), e.getValue().template());
        }
        Map<String, RoutingScopeDef> scopesIn = parsed.scopes();

        // ---- Old state (DB system-of-record; old and new row shapes hydrate the same way).
        Map<String, Map<String, Object>> oldContainers = allContainers();
        Map<String, Template> oldTemplates = new LinkedHashMap<>();
        for (Template t : allTemplates(oldContainers)) {
            oldTemplates.put(t.templateId(), t);
        }
        Map<String, RoutingScopeDef> oldScopes = new LinkedHashMap<>();
        for (RoutingScopeDef scope : listScopes()) {
            oldScopes.put(scope.scopeId(), scope);
        }

        // ---- Diff: template change set / reference switch / routing exclusion.
        Set<String> changedIds = new HashSet<>();
        for (Map.Entry<String, Template> e : templatesIn.entrySet()) {
            Template old = oldTemplates.get(e.getKey());
            if (old == null || !"none".equals(diffClass(e.getValue(), old))) {
                changedIds.add(e.getKey());
            }
        }
        Set<String> refSwitched = new HashSet<>();
        // Routing exclusion (scope affinity hold, #152): expr changed (lost rights) or active -> inactive
        // (expires_at moved into the past; enabled is gone, "off" = removal via fan-out step 3). Index reordering is
        // NOT included (reordering does not exclude hits, existing sessions are untouched), nor are template
        // reference switches (they use the existing version sunset).
        Set<String> routingExcluded = new TreeSet<>();
        for (Map.Entry<String, RoutingScopeDef> e : scopesIn.entrySet()) {
            RoutingScopeDef old = oldScopes.get(e.getKey());
            if (old == null) {
                continue;
            }
            RoutingScopeDef scope = e.getValue();
            if (!old.templateId().equals(scope.templateId())) {
                refSwitched.add(e.getKey());
            }
            if (!old.expr().equals(scope.expr()) || (old.isActive() && !scope.isActive())) {
                routingExcluded.add(e.getKey());
            }
        }
        Set<String> affectedSet = new TreeSet<>(refSwitched);
        for (Map.Entry<String, RoutingScopeDef> e : scopesIn.entrySet()) {
            if (changedIds.contains(e.getValue().templateId())) {
                affectedSet.add(e.getKey());
            }
        }
        List<String> affected = new ArrayList<>(affectedSet);

        // ---- Sunset intermediate-state check (before writing the DB: a rejection leaves DB/Redis untouched;
        //      M-phase semantics, applies to every affected scope). The check is by version against the CURRENT
        //      effective version (= the version the last commit already promised to drain, isomorphic to the
        //      config_refresh gate comparing the current generation): only pods in registered minus candidates
        //      whose deploy_ver differs from the current version are real "sunset pending reclaim". The NEW payload
        //      version is NOT used: on a version change the current idle pods always differ from the new version
        //      and would be misjudged as leftovers, while ver==cfg keeps them protected by the min_idle floor, so
        //      waiting for them means a permanent 409 on the config plane. Out-of-set pods with ver == current
        //      version are the legal idle_consider intermediate state (HLD 5.1), reclaimed right after this commit
        //      by the fan-out step 2 soft removal plus version-aware reclaim. New scopes / legacy without version:
        //      nothing promised to drain, let through.
        for (String sid : affected) {
            RoutingScopeDef oldScope = oldScopes.get(sid);
            Template oldTpl = oldScope != null ? oldTemplates.get(oldScope.templateId()) : null;
            String curVer = oldTpl != null ? oldTpl.deployVer() : "";
            List<String> pending = sunsetPendingPods(sid, curVer);
            if (!pending.isEmpty()) {
                throw new ConfigSyncBusy("scope " + sid + " still has sunset pods pending reclaim: "
                        + PyCompat.repr(pending));
            }
        }

        // ---- Write DB (snapshot replacement, ONE transaction, all or nothing: a mid-way failure of independent
        //      commits would leave a half-synced DB that ensure_snapshot freezes into the routing snapshot after a
        //      restart: deleted scopes revive, template versions mix, decisions drift and are hard to trace).
        //      Order: containers before templates (template references never dangle), then scopes, then container
        //      GC (container_id not in this batch is deleted; an empty full sync clears the container rows).
        //      Red line kept: the transaction precedes snapshot rebuild/push, a failure propagates with zero Redis
        //      side effects.
        Set<String> deletedTemplateIds = new TreeSet<>(oldTemplates.keySet());
        deletedTemplateIds.removeAll(templatesIn.keySet());
        Set<String> deletedScopeIds = new TreeSet<>(oldScopes.keySet());
        deletedScopeIds.removeAll(scopesIn.keySet());
        int containersDeleted = inTransaction(() -> {
            int deleted = 0;
            for (Map.Entry<String, Map<String, Object>> e : parsed.containerRows().entrySet()) {
                Map<String, Object> row = new LinkedHashMap<>(e.getValue());
                row.put("cluster_id", TENANT_ID);
                upsertRowTx(CONTAINER_TABLE, "container_id", e.getKey(), row);
            }
            for (Map.Entry<String, TemplateSync> e : parsed.templates().entrySet()) {
                TemplateSync ts = e.getValue();
                upsertRowTx(TEMPLATE_TABLE, "template_id", e.getKey(), ConfigStoreModule.rowFromTemplateSplit(
                        ts.template(), ts.mainContainerId(), ts.sidecarContainerIds(), ts.volumesColumn(),
                        ts.initSidecarContainerIds()));
            }
            for (String tid : deletedTemplateIds) {
                deleteTx(TEMPLATE_TABLE, "template_id", tid);
            }
            for (RoutingScopeDef scope : scopesIn.values()) {
                upsertRowTx(ROUTING_SCOPE_TABLE, "scope_id", scope.scopeId(), ConfigStoreModule.scopeRow(scope));
            }
            for (String sid : deletedScopeIds) {
                deleteTx(ROUTING_SCOPE_TABLE, "scope_id", sid);
            }
            Set<String> staleContainers = new TreeSet<>(oldContainers.keySet());
            staleContainers.removeAll(parsed.containerRows().keySet());
            for (String cid : staleContainers) {
                if (deleteTx(CONTAINER_TABLE, "container_id", cid)) {
                    deleted++;
                }
            }
            return deleted;
        });

        // ---- Rebuild the snapshot (read the final DB state back, atomic SET; class B takes effect here).
        rebuildSnapshot();

        // ---- Routing-exclusion sunset (scope affinity hold, #152): scopes whose expr changed or that went from
        //      active to inactive bump the generation first; the following fan-out step 1 push uses the gen lag to
        //      stamp the drain epoch (sunset + session_ttl, same philosophy as the #151 drain window): existing
        //      sessions keep the old pool inside the window (route affinity hold), after the pods are reclaimed old
        //      sessions rebind to the new rules; new sessions use the new rules immediately. After the bump the
        //      candidate set is soft-removed as well, so new sessions do not first-fit onto old-generation pods
        //      during the drain. Ordering red line: the bump must precede the fan-out step 1 push (the epoch stamp
        //      depends on the gen lag). Failures warn and do not raise: the DB is committed, a scope that lost its
        //      bump degrades to the soft bound (pod_ttl reclaim after sessions end), same as push_or_warn.
        for (String sid : routingExcluded) {
            bumpOrWarn(sid);
            try {
                softRemoveAllPods(sid);
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": a failed soft removal does not block the fan-out; the next
                // round can catch up.
                LOG.error("routing sunset soft-remove failed: scope={}", sid, exc);
            }
        }

        // ---- Fan-out step 1: eager warm-up. Every active scope pushes pool parameters + pod_spec; disabled/expired
        //      scopes push min_idle=0 to stop warm-up (same natural drain as deleted scopes). Only with pod_spec
        //      does RM store pod_spec_json/deploy_ver so autoscale can warm min_idle without requests.
        for (Map.Entry<String, RoutingScopeDef> e : scopesIn.entrySet()) {
            RoutingScopeDef scope = e.getValue();
            Template template = templatesIn.get(scope.templateId());
            if (!scope.isActive()) {
                Map<String, Object> pool = new LinkedHashMap<>(template.poolConfig());
                pool.put("min_idle_pods", 0);
                pushOrWarn(e.getKey(), pool, null);
                continue;
            }
            pushOrWarn(e.getKey(), template.poolConfig(), template.deploySubset());
        }

        // ---- Fan-out step 2: candidate-set version convergence (declarative, not one-shot). For EVERY active
        //      scope, ZREM the pods whose deploy_ver differs from the current version out of the candidate set (no
        //      new traffic; existing session affinity is kept, old idle pods are reclaimed version-aware). No
        //      longer diff driven: after a mid-way failure following the DB write, or a retry with the same
        //      payload, diff==none would skip the soft removal and old pods would keep taking new traffic forever;
        //      recomputing every round converges naturally.
        for (Map.Entry<String, RoutingScopeDef> e : scopesIn.entrySet()) {
            RoutingScopeDef scope = e.getValue();
            if (!scope.isActive()) {
                continue;
            }
            String newVer = templatesIn.get(scope.templateId()).deployVer();
            List<String> removed = softRemoveStalePods(e.getKey(), newVer);
            if (!removed.isEmpty()) {
                LOG.info("config_sync version convergence: scope={} removed_pods={} new_ver={}",
                        e.getKey(), PyCompat.repr(removed), newVer);
            }
        }

        // ---- Fan-out step 3: deleted scopes -> bump sunset + push min_idle=0 (stop warm-up; existing sessions
        //      keep the old pool inside the drain window, rebind to the new rules after reclaim). Target set = RM
        //      known scopes plus DB old scopes minus this payload: the RM config key is the real source of phantom
        //      warm-up, while DB old_scopes forget a scope once its row is deleted; looking only at the DB, one
        //      failed push (interrupted by a rolling restart) would never get its min_idle=0 delivered.
        Set<String> rmKnown = new HashSet<>();
        if (knownRmScopes != null) {
            try {
                rmKnown = new HashSet<>(knownRmScopes.knownScopeIds());
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": an enumeration failure falls back to the DB view.
                LOG.error("known_rm_scopes failed, falling back to db diff", exc);
            }
        }
        Set<String> drainTargets = new TreeSet<>(rmKnown);
        drainTargets.addAll(oldScopes.keySet());
        drainTargets.removeAll(scopesIn.keySet());
        for (String sid : drainTargets) {
            // A scope deleted in this batch is the strongest exclusion: after the bump sunset, the push below
            // stamps the drain epoch through the gen lag (only once, on first deletion; stale deletions in rm_known
            // only re-push min_idle=0 every round, without re-bumping). Existing sessions keep the old pool inside
            // the window (affinity hold) and rebind to the new rules after reclaim.
            RoutingScopeDef oldScope = oldScopes.get(sid);
            if (oldScope != null) {
                bumpOrWarn(sid);
            }
            Template oldTpl = oldScope != null ? oldTemplates.get(oldScope.templateId()) : null;
            // retired=1: the scope is no longer in any payload, so RM reconcile deletes its config and drops it
            // from the index once it has drained (otherwise the config key is never deleted and the zombies
            // traversed every tick and re-pushed by every sync only grow). Active/disabled scopes use fan-out
            // step 1 and always have retired=0: disabled is not retired, re-enabling needs no RM-side rebuild.
            Map<String, Object> pool = new LinkedHashMap<>();
            if (oldTpl != null) {
                pool.putAll(oldTpl.poolConfig());
                pool.put("min_idle_pods", 0);
                pool.put("retired", 1);
            } else {
                pool.put("min_idle_pods", 0);
                pool.put("max_pods", 1);
                pool.put("pod_ttl", 300);
                pool.put("session_ttl", 60);
                pool.put("retired", 1);
            }
            pushOrWarn(sid, pool, null);
            // Routing mode: clear the external declaration table (warn-only, same as push: the DB is committed).
            // The exemption ends with the declaration, so the bump sunset + reclaim drain above take effect on
            // external pods immediately (purge still does not physically delete); this loop re-pushes every round
            // and naturally retries a lost drop.
            dropDeclaredOrWarn(sid);
        }

        Set<String> routingSunset = new TreeSet<>(routingExcluded);
        routingSunset.addAll(deletedScopeIds);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("templates_synced", templatesIn.size());
        result.put("templates_deleted", deletedTemplateIds.size());
        result.put("containers_synced", parsed.containerRows().size());
        result.put("containers_deleted", containersDeleted);
        result.put("scopes_synced", scopesIn.size());
        result.put("scopes_deleted", deletedScopeIds.size());
        result.put("affected_scopes", affected);
        // Routing-exclusion sunset set (expr changed / active -> inactive / deleted in this batch): the generation
        // was bumped, existing sessions are reclaimed within the RM drain window (scope affinity hold, #152).
        result.put("routing_sunset", new ArrayList<>(routingSunset));
        result.put("wildcard_present", parsed.wildcard());
        return result;
    }

    /**
     * Pushes RM pool parameters; a failure only warns and does not abort (DB/snapshot are consistent already; the
     * next push or the first acquire converges).
     */
    private void pushOrWarn(String scopeId, Map<String, Object> pool, Map<String, Object> podSpec) {
        if (push == null) {
            return;
        }
        try {
            push.push(scopeId, pool, podSpec);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception": warm-up is deferred, never fatal.
            LOG.error("push pool config failed (scope={} fields={}) -- warm-up deferred to next "
                    + "config_sync/first acquire", scopeId,
                    PyCompat.repr(new ArrayList<>(new TreeSet<>(pool.keySet()))), exc);
        }
    }

    /**
     * Generation bump of a routing-exclusion change (diff driven); a failure only warns and does not abort.
     *
     * <p>The DB is committed, raising would only leave a larger half-synced surface; a scope that lost its bump
     * degrades to the soft bound: after existing sessions end, pods turn idle and are reclaimed after pod_ttl
     * (same as the natural drain of fan-out step 3).
     */
    private void bumpOrWarn(String scopeId) {
        if (bumpGeneration == null) {
            return;
        }
        try {
            bumpGeneration.bump(scopeId);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception".
            LOG.error("routing sunset bump failed (scope={}) -- old sessions degrade to natural-drain bound",
                    scopeId, exc);
        }
    }

    /**
     * Clears the external declaration table (routing mode, scope deletion path); a failure only warns.
     *
     * <p>A leftover declaration keeps external pods exempt from version retirement (scope deleted but immortal);
     * fan-out step 3 re-pushes min_idle=0 for deleted scopes every round, so this drop is retried with it.
     */
    private void dropDeclaredOrWarn(String scopeId) {
        if (dropDeclared == null) {
            return;
        }
        try {
            dropDeclared.drop(scopeId);
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception".
            LOG.error("drop_declared failed (scope={}) -- external pods keep version exemption until next "
                    + "config_sync retry", scopeId, exc);
        }
    }

    /**
     * Forced refresh inside the lock: sunset intermediate-state check, per-scope bump, push, full soft removal.
     *
     * <p>A non-null {@code templateId} only handles that template's scopes (periodic refresh). Only DB-live scopes
     * are traversed (phantom scopes belong to the config_sync fan-out step 3 drain path). Ordering red line: bump
     * before ZREM. The only dangerous order is "ZREM without bump": an old pod removed while still the current
     * generation is a warm pod protected by the min_idle floor, permanently squatting max_pods without triggering
     * a rebuild. With the bump first, every mid-way failure converges to "old pods temporarily keep taking new
     * traffic" and a retry after the lock expires converges; there is no stranded state.
     */
    private Map<String, Object> configRefreshLocked(String templateId) {
        Map<String, Template> templates = new LinkedHashMap<>();
        for (Template t : allTemplates(null)) {
            templates.put(t.templateId(), t);
        }
        List<RoutingScopeDef> scopes = new ArrayList<>();
        for (RoutingScopeDef scope : listScopes()) {
            if (templateId != null && !scope.templateId().equals(templateId)) {
                continue;
            }
            if (templates.get(scope.templateId()) == null) {
                // Dangling reference (template row corrupt / deleted concurrently): skip, same tolerance as
                // match_scope.
                LOG.warn("config_refresh skip scope (template missing/corrupt): scope={} template={}",
                        scope.scopeId(), scope.templateId());
                continue;
            }
            scopes.add(scope);
        }
        // ---- Sunset intermediate-state check (before any bump: a rejection has zero DB/Redis side effects, same
        //      semantics as the config_sync pre-write guard, but the criterion is the GENERATION: refresh does not
        //      change deploy_ver, so old-generation pods of the previous refresh can only be identified by
        //      generation). Without the check, consecutive refreshes pile up several sunset generations squatting
        //      max_pods, and with a small max_pods the rolling window gets welded shut. Reclaim converges through
        //      generation-aware reclaim, so the gate never 409s forever. Old-generation pods still IN the candidate
        //      set are not blocked (a sunset ZREM interleaved with a concurrent follower REGISTER_POD in the same
        //      second re-registers an old pod into the candidate set; with continuously touched sessions it is
        //      never released by reconcile, so waiting for it means waiting for the session lifetime). Letting
        //      them through matches the config_sync gate skipping in-set pods, and it self-heals: this refresh's
        //      full soft removal ZREMs it, reconcile releases it into idle within 30s, reclaim collects it after
        //      the drain window (drain_until = sunset + session_ttl, graceful drain since 2026-09-17).
        if (sunsetPending != null) {
            for (RoutingScopeDef scope : scopes) {
                List<String> pending = sunsetPending.pendingPods(scope.scopeId());
                if (pending != null && !pending.isEmpty()) {
                    Set<String> inCandidates = new HashSet<>(state.scopePodIds(scope.scopeId()));
                    List<String> filtered = new ArrayList<>();
                    for (String p : pending) {
                        if (!inCandidates.contains(p)) {
                            filtered.add(p);
                        }
                    }
                    pending = filtered;
                }
                if (pending != null && !pending.isEmpty()) {
                    throw new ConfigSyncBusy("scope " + scope.scopeId() + " still has sunset pods pending reclaim: "
                            + PyCompat.repr(pending));
                }
            }
        }
        Map<String, Object> generations = new LinkedHashMap<>();
        int podsSunset = 0;
        for (RoutingScopeDef scope : scopes) {
            // 1. Generation sunset (strict: a failure propagates and aborts; this scope is not removed yet, a retry
            //    converges).
            int generation = bumpGeneration.bump(scope.scopeId());
            generations.put(scope.scopeId(), generation);
            // 2. Re-push pool parameters + pod_spec (values unchanged, keeps the RM cache/warm-up ready; failures
            //    only warn: refresh changes no config, scope:config old and new values are equal, benign).
            //    Expired scopes only sunset, no warm keeping (is_active is a pure, time-aware expiry check): push
            //    min_idle=0 without pod_spec, otherwise one forced refresh would re-warm a stopped pool with the
            //    template min_idle (#154 family half-dead state).
            Template template = templates.get(scope.templateId());
            if (!scope.isActive()) {
                Map<String, Object> pool = new LinkedHashMap<>(template.poolConfig());
                pool.put("min_idle_pods", 0);
                pushOrWarn(scope.scopeId(), pool, null);
            } else {
                pushOrWarn(scope.scopeId(), template.poolConfig(), template.deploySubset());
            }
            // 3. Full soft removal of the candidate set (strict: failures propagate; from now on old pods take no
            //    new sessions).
            List<String> removed = softRemoveAllPods(scope.scopeId());
            podsSunset += removed.size();
            if (!removed.isEmpty()) {
                LOG.info("config_refresh sunset: scope={} generation={} pods={}",
                        scope.scopeId(), generation, PyCompat.repr(removed));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("scopes_refreshed", generations.size());
        result.put("pods_sunset", podsSunset);
        result.put("generations", generations);
        if (templateId != null) {
            result.put("template_id", templateId);
        }
        return result;
    }

    // ---- transactional write primitives (config_sync only; the read path still uses the high-level CRUD)

    /**
     * Runs the work in one transaction of the shared DB (Python: {@code session_factory()} single-transaction
     * multi-write, equivalent to {@code SystemContext.transaction()}). Handlers without transaction support run the
     * work directly.
     */
    private <T> T inTransaction(Supplier<T> work) {
        if (db instanceof SQLAlchemyHandler) {
            return ((SQLAlchemyHandler) db).inTransaction(status -> work.get());
        }
        return work.get();
    }

    /**
     * Upsert inside the transaction (existence check, then update/insert).
     *
     * <p>Timestamps follow the high-level CRUD semantics: created_at only on the first write, updated_at on every
     * write. Inserts apply the column defaults for omitted columns.
     */
    private void upsertRowTx(String tableName, String keyCol, String keyVal, Map<String, Object> row) {
        Map<String, Object> filter = Map.of(keyCol, keyVal);
        boolean exists = db.get(tableName, filter).isPresent();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Map<String, Object> values = new LinkedHashMap<>(row);
        values.put("updated_at", now);
        if (exists) {
            db.update(tableName, filter, values);
        } else {
            values.put("created_at", now);
            db.create(tableName, values);
        }
    }

    /**
     * Deletes by key inside the transaction (true when a row was deleted, used for container GC counting).
     */
    private boolean deleteTx(String tableName, String keyCol, String keyVal) {
        return db.delete(tableName, Map.of(keyCol, keyVal));
    }

    private List<Template> allTemplates(Map<String, Map<String, Object>> containers) {
        List<Map<String, Object>> rows = db.listRecords(TEMPLATE_TABLE, null, TEMPLATE_LIST_LIMIT, 0);
        Map<String, Map<String, Object>> byId = containers == null ? allContainers() : containers;
        List<Template> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            ConfigStoreModule.templateFromRow(r, byId).ifPresent(out::add);
        }
        return out;
    }

    /**
     * container_id to internal canonical spec (hydration join; no SQL JOIN, built as a map in process).
     */
    private Map<String, Map<String, Object>> allContainers() {
        List<Map<String, Object>> rows = db.listRecords(CONTAINER_TABLE, null, TEMPLATE_LIST_LIMIT, 0);
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            Optional<Map<String, Object>> spec = ContainerSpec.containerSpecFromRow(r);
            if (spec.isPresent() && PyCompat.truthy(spec.get().get("container_id"))) {
                out.put(PyCompat.str(spec.get().get("container_id")), spec.get());
            }
        }
        return out;
    }

    // ---- change fan-out helpers (M-phase mechanism)

    /**
     * Class A/B decision: deploy_ver differs gives "A"; only policy fields changed gives "B"; no change gives
     * "none".
     *
     * @param newTemplate new template
     * @param old old template or null
     * @return "A", "B" or "none"
     */
    static String diffClass(Template newTemplate, Template old) {
        if (old == null) {
            return "B";
        }
        if (!newTemplate.deployVer().equals(old.deployVer())) {
            return "A";
        }
        for (String field : SpecFields.POLICY_FIELDS) {
            if (!Objects.equals(ConfigStoreModule.templateField(newTemplate, field),
                    ConfigStoreModule.templateField(old, field))) {
                return "B";
            }
        }
        return "none";
    }

    /**
     * ZREMs pods whose deploy_ver does not match out of the scope:pods candidate set (same mechanism as
     * idle_consider).
     *
     * <p>Externally declared members are exempt (routing mode, 2026-10): external pods are version independent;
     * removing them would only oscillate ("sync removes every round, acquire reuses and re-registers"). Their
     * physical spec is managed by the customer's StatefulSet, class-A changes are meaningless for them.
     */
    private List<String> softRemoveStalePods(String scopeId, String newDeployVer) {
        Set<String> declared = new HashSet<>();
        if (declaredPods != null) {
            try {
                declared = new HashSet<>(declaredPods.declaredPods(scopeId));
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": a failed query degrades to no exemption (conservative removal).
                LOG.error("declared_pods query failed, exemption skipped: scope={}", scopeId, exc);
            }
        }
        List<String> removed = new ArrayList<>();
        for (String podId : state.scopePodIds(scopeId)) {
            if (declared.contains(podId)) {
                continue;
            }
            if (!newDeployVer.equals(state.podDeployVer(scopeId, podId))) {
                state.redis().opsForZSet().remove(state.k().scopePods(scopeId), podId);
                removed.add(podId);
            }
        }
        return removed;
    }

    /**
     * ZREMs every member of the scope candidate set (config_refresh soft removal, no version filter).
     *
     * <p>Only SM candidate-set members are counted; RM warm pods never routed are not in the set and not counted,
     * but they are sunset by generation as well (the acquire generation filter does not reuse them).
     */
    private List<String> softRemoveAllPods(String scopeId) {
        List<String> removed = new ArrayList<>(state.scopePodIds(scopeId));
        for (String podId : removed) {
            state.redis().opsForZSet().remove(state.k().scopePods(scopeId), podId);
        }
        return removed;
    }

    /**
     * Sunset intermediate-state check: pods in registered minus candidates whose deploy_ver differs from the
     * current effective version.
     *
     * <p>Current effective version = the baseline the last commit promised to drain (NOT the new payload version:
     * on a version change the current idle pods always differ from the new version and would be misjudged as
     * leftovers; with min_idle >= 1 the floor protection never reclaims them, a permanent 409). Out-of-set pods
     * with ver == current version are the legal idle_consider intermediate state and do not count (soft-removed by
     * fan-out step 2 after this commit); only a different version is a real sunset leftover of the previous change
     * (soft-removed, reclaim draining). An empty baseline (new scope / legacy hand-written config) promised no
     * drain and never counts. Entries whose info is already gone (ghosts) cannot be attributed and do not count.
     */
    private List<String> sunsetPendingPods(String scopeId, String curDeployVer) {
        List<String> pending = new ArrayList<>();
        if (curDeployVer == null || curDeployVer.isEmpty()) {
            return pending;
        }
        Collection<String> registered = state.registeredPods();
        String prefix = scopeId + ":";
        Set<String> inCandidates = new HashSet<>(state.scopePodIds(scopeId));
        for (String entry : registered) {
            if (!entry.startsWith(prefix)) {
                continue;
            }
            String podId = entry.substring(prefix.length());
            if (inCandidates.contains(podId)) {
                continue;
            }
            String ver = state.podDeployVer(scopeId, podId);
            if (ver != null && !ver.isEmpty() && !ver.equals(curDeployVer)) {
                pending.add(podId);
            }
        }
        return pending;
    }

    /**
     * Python {@code list(value)} for JSON values: lists copy, strings split into characters, dicts give their
     * keys; other values raise like Python's TypeError.
     */
    private static List<Object> pyList(Object value) {
        List<Object> out = new ArrayList<>();
        if (value instanceof Collection) {
            out.addAll((Collection<?>) value);
        } else if (value instanceof Map) {
            out.addAll(((Map<?, ?>) value).keySet());
        } else if (value instanceof String) {
            ((String) value).codePoints().forEach(cp -> out.add(new String(Character.toChars(cp))));
        } else {
            // Python list(value) raises TypeError (not InvalidParams) for non-iterables: an internal error.
            throw new IllegalArgumentException(
                    "'" + ConfigStoreModule.pyTypeName(value) + "' object is not iterable");
        }
        return out;
    }

    /** Named daemon thread factory for the watchdog executor. */
    private static final class NamedDaemonThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger();

        NamedDaemonThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, prefix + "-" + counter.incrementAndGet());
            t.setDaemon(true);
            t.setUncaughtExceptionHandler((th, ex) -> LOG.error("uncaught exception in {}", th.getName(), ex));
            return t;
        }
    }
}
