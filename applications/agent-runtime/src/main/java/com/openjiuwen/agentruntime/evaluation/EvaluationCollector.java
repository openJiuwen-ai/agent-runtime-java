/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.evaluation;

import com.openjiuwen.agentruntime.Util;
import com.openjiuwen.agentruntime.resourcemanager.ResourceState;
import com.openjiuwen.agentruntime.sessionmanager.Routing;
import com.openjiuwen.agentruntime.sessionmanager.RoutingScopeDef;
import com.openjiuwen.agentruntime.sessionmanager.RoutingSnapshot;
import com.openjiuwen.agentruntime.sessionmanager.SessionState;
import com.openjiuwen.agentruntime.sessionmanager.Template;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Port of agent_runtime/evaluation/collector.py (class EvaluationCollector).
 *
 * <p>Scope inventory + periodic sampling (on_tick of the sys_sample job).
 *
 * <p><b>Read-only snapshot discipline</b>: the inventory and sampling read the raw routing snapshot
 * ({@code routing_snapshot_raw}); missing or corrupt means an empty inventory for this tick. It <b>never uses
 * {@code routing_snapshot_view()}</b>, which on a missing snapshot rebuilds from the DB, writes Redis back and
 * eagerly pre-warms standby Pods, breaking the H0 contract "the service never starts Pods by merely running"
 * (verified by the real-environment gate on 2026-09-03).
 *
 * @since 2026-12-18
 */
@Component
public class EvaluationCollector {
    private static final Logger LOG = LoggerFactory.getLogger(EvaluationCollector.class);

    private final EvaluationState state;
    private final SessionState sm;
    private final ResourceState rm;
    private final Clock clock;

    /**
     * Spring constructor.
     *
     * @param evalState evaluation state facade
     * @param smState session state (read-only accessors)
     * @param rmState resource state (read-only accessors)
     * @param clock clock for sample timestamps
     */
    @Autowired
    public EvaluationCollector(EvaluationState evalState, SessionState smState, ResourceState rmState, Clock clock) {
        this.state = Objects.requireNonNull(evalState, "evalState");
        this.sm = Objects.requireNonNull(smState, "smState");
        this.rm = Objects.requireNonNull(rmState, "rmState");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Creates the collector with the system UTC clock.
     *
     * @param evalState evaluation state facade
     * @param smState session state (read-only accessors)
     * @param rmState resource state (read-only accessors)
     */
    public EvaluationCollector(EvaluationState evalState, SessionState smState, ResourceState rmState) {
        this(evalState, smState, rmState, Clock.systemUTC());
    }

    /**
     * Evaluation state facade (Python {@code self.state}).
     *
     * @return the facade
     */
    public EvaluationState state() {
        return state;
    }

    // -------------------------------------------------------------- scope inventory

    /** Read-only snapshot; missing/corrupt means empty (the caller skips the tick, no DB rebuild). */
    private Optional<RoutingSnapshot> snapshot() {
        String raw = sm.routingSnapshotRaw();
        if (raw == null || raw.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Routing.snapshotFromJson(raw));
        } catch (IllegalArgumentException exc) {
            LOG.warn("eval snapshot corrupt, skip this tick");
            return Optional.empty();
        }
    }

    /**
     * Inventory of the union of RM-known scopes and routing snapshot scopes (shared by visualization and
     * evaluation).
     *
     * <p>Each row: {@code scope_id, phase, routing} (snapshot {@link RoutingScopeDef} or null), {@code template}
     * (snapshot {@link Template} or null), {@code rm_config} (RM config HASH or an empty map),
     * {@code pods/idle/deploying}, {@code session_count}. Phases are the {@code PHASE_*} constants of
     * {@link Collector}. (waiters were removed together with the wait queue dropped by the 2026-09 scenario F
     * fast-fail.) A missing snapshot gives an empty inventory (config not pushed yet / database just cleared;
     * RM orphan classification is equally invalid then, retry next tick).
     *
     * @return rows sorted by scope id
     */
    public List<Map<String, Object>> scopeInventory() {
        Optional<RoutingSnapshot> maybeSnapshot = snapshot();
        if (maybeSnapshot.isEmpty()) {
            return new ArrayList<>();
        }
        RoutingSnapshot snapshot = maybeSnapshot.get();
        Set<String> rmIds = new HashSet<>(rm.knownScopeIds());
        Map<String, RoutingScopeDef> snapScopes = new LinkedHashMap<>();
        for (RoutingScopeDef sc : snapshot.scopes()) {
            snapScopes.put(sc.scopeId(), sc);
        }

        Set<String> allIds = new TreeSet<>(rmIds);
        allIds.addAll(snapScopes.keySet());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String scopeId : allIds) {
            RoutingScopeDef routing = snapScopes.get(scopeId);
            Template template = routing != null ? snapshot.templates().get(routing.templateId()) : null;
            boolean inRm = rmIds.contains(scopeId);
            Map<String, String> rmConfig = inRm ? rm.loadScopeConfig(scopeId) : Map.of();
            String phase = phase(scopeId, routing, template, inRm);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scope_id", scopeId);
            row.put("phase", phase);
            row.put("routing", routing);
            row.put("template", template);
            row.put("rm_config", rmConfig);
            row.put("pods", rm.podCount(scopeId));
            row.put("idle", rm.idlePods(scopeId).size());
            row.put("deploying", rm.deployingCount(scopeId));
            row.put("session_count", sm.scopeSessionCount(scopeId));
            rows.add(row);
        }
        return rows;
    }

    /**
     * Phase classification of one scope.
     *
     * @param scopeId scope id (unused, kept for signature parity)
     * @param routing snapshot scope definition or null
     * @param template snapshot template or null
     * @param inRm whether the RM knows the scope
     * @return one of the {@code PHASE_*} constants
     */
    static String phase(String scopeId, RoutingScopeDef routing, Template template, boolean inRm) {
        if (routing == null) {
            return Collector.PHASE_ORPHAN_RM;
        }
        // Lifecycle = existence + expires_at (enabled was removed, 2026-09-drop-enabled-fields):
        // expired or dangling template reference -> disabled.
        if (!routing.isActive() || template == null) {
            return Collector.PHASE_DISABLED;
        }
        if (!inRm) {
            // Snapshot active but the RM has no config key: config_sync push failed or has not happened yet.
            return Collector.PHASE_MISSING_RM_CFG;
        }
        return Collector.PHASE_ACTIVE;
    }

    // -------------------------------------------------------------- periodic sampling

    /**
     * sys_sample on_tick: samples every scope (pool state + counter snapshot) into the ZSET.
     *
     * <p>Counters increase monotonically, so the difference between adjacent samples is the rate; all dynamic
     * rules derive from the sample series without separate history counter keys. Failures are isolated per
     * scope (following the autoscale_once precedent).
     */
    public void sampleOnce() {
        long t0 = System.nanoTime();
        int sampled = 0;
        int failed = 0;
        for (Map<String, Object> row : scopeInventory()) {
            String scopeId = (String) row.get("scope_id");
            try {
                Map<String, Long> counters = state.readCounters(scopeId);
                long t = Util.nowTs(clock);
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("t", t);
                record.put("p", row.get("pods"));
                record.put("i", row.get("idle"));
                record.put("d", row.get("deploying"));
                record.put("s", row.get("session_count"));
                record.put("rt", counters.getOrDefault("route_total", 0L));
                record.put("ef", counters.getOrDefault("route_err_scope_full", 0L));
                record.put("en", counters.getOrDefault("route_err_no_pod_available", 0L));
                record.put("ad", counters.getOrDefault("acq_deployed", 0L));
                record.put("ar", counters.getOrDefault("acq_reuse", 0L));
                record.put("rc", counters.getOrDefault("ev_reclaimed", 0L));
                record.put("dd", counters.getOrDefault("ev_pod_dead", 0L));
                state.addSample(scopeId, t, record);
                sampled += 1;
            } catch (RuntimeException exc) {
                // Mirrors Python "except Exception": per-scope isolation, retried next tick.
                failed += 1;
                LOG.error("eval sample failed: scope={}", scopeId, exc);
            }
        }
        LOG.debug("eval sample tick: sampled={} failed={} duration_ms={}",
            sampled, failed, Math.round((System.nanoTime() - t0) / 1_000_000.0));
    }
}
