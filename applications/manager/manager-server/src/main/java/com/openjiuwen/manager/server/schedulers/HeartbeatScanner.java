/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schedulers;

import com.openjiuwen.manager.server.core.instance.ConfigHostProbe;
import com.openjiuwen.manager.server.core.instance.InstanceServiceModule;
import com.openjiuwen.manager.server.infrastructure.DevMode;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.manager.server.models.InstanceModels;
import com.openjiuwen.runtime.foundation.db.DbHandler;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of manager_server/schedulers/heartbeat_scanner.py.
 *
 * <p>Periodic inspection: the Manager actively probes Gateway / Runtime and updates online/offline.
 *
 * <p>Scan lock for multi-replica leader election: a native atomic {@code SET NX PX}. Both the TTL and the scan
 * interval are configurable (settings); the lock expires before the next round, so every round is contended anew.
 * When a replica dies the lock is released automatically and another replica takes over. The replica that wins the
 * lock runs this round's scan; the others skip it.
 *
 * @since 2026-12-18
 */
@Component
public class HeartbeatScanner {
    /** Python {@code _SCAN_LOCK_KEY} (prefixed with {@code REDIS_KEY_PREFIX}). */
    public static final String SCAN_LOCK_KEY = "manager:heartbeat:scan-lock";

    private static final Logger LOG = LoggerFactory.getLogger(HeartbeatScanner.class);

    private static final String TABLE = InstanceModels.INSTANCE_INFO_TABLE_DEF.tableName();

    private static final double PROBE_TIMEOUT = 5.0;

    private static final int PROBE_CONCURRENCY = 20;

    private static final int LIST_LIMIT = 10_000;

    private static final List<String> SIDES = List.of("gateway", "runtime");

    private static final int MIN_INTERVAL_SECONDS = 15;

    private static final int DEFAULT_INTERVAL_SECONDS = 60;

    private final ConfigHostProbe configHostProbe;

    private final ObjectProvider<InstanceServiceModule> instanceService;

    private final DevMode devMode;

    private final Settings settings;

    /** Bounded pool replacing {@code asyncio.Semaphore(_PROBE_CONCURRENCY)}; queue holds at most 2 probes per row. */
    private final ThreadPoolExecutor probeExecutor;

    private final ReentrantLock loopLock = new ReentrantLock();

    private Thread loopThread;

    private CountDownLatch loopStop;

    /**
     * Creates the bean.
     *
     * @param configHostProbe host probe ({@code check_config_host_alive})
     * @param instanceService instance service module functions ({@code apply_health_probe_result}), lazy
     * @param devMode local offline development switch
     * @param settings Manager settings
     */
    public HeartbeatScanner(ConfigHostProbe configHostProbe, ObjectProvider<InstanceServiceModule> instanceService,
            DevMode devMode, Settings settings) {
        this.configHostProbe = configHostProbe;
        this.instanceService = instanceService;
        this.devMode = devMode;
        this.settings = settings;
        this.probeExecutor = new ThreadPoolExecutor(PROBE_CONCURRENCY, PROBE_CONCURRENCY, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(LIST_LIMIT * SIDES.size()), namedThreads("heartbeat-probe-"));
        this.probeExecutor.allowCoreThreadTimeOut(true);
    }

    private static ThreadFactory namedThreads(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, exc) -> LOG.warn("uncaught error in {}", t.getName(), exc));
            return thread;
        };
    }

    /** Result of one probe; {@code alive} is empty when the probe was skipped (no host). */
    private record ProbeResult(String clusterId, String side, Optional<Boolean> alive) {
    }

    private ProbeResult probeOneSide(DbHandler handler, String clusterId, String side, Object host) {
        String base = host == null ? "" : stripTrailingSlash(String.valueOf(host).strip());
        if (base.isEmpty()) {
            return new ProbeResult(clusterId, side, Optional.empty());
        }
        boolean alive = configHostProbe.checkConfigHostAlive(base, side, PROBE_TIMEOUT);
        instanceService.getObject().applyHealthProbeResult(handler, clusterId, side, alive);
        return new ProbeResult(clusterId, side, Optional.of(alive));
    }

    private static String stripTrailingSlash(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '/') {
            end--;
        }
        return text.substring(0, end);
    }

    private static boolean truthy(Object value) {
        return value != null && !(value instanceof String && ((String) value).isEmpty());
    }

    /**
     * Runs one probe round over every instance that has a probe address.
     *
     * @param handler database handler
     * @return {@code probed}, {@code alive}, {@code dead} and {@code skipped} counts
     */
    public Map<String, Integer> scanInstanceHealthOnce(DbHandler handler) {
        List<Map<String, Object>> rows = handler.listRecords(TABLE, Map.of(), LIST_LIMIT, 0);
        if (devMode.offlineDevEnabled()) {
            int skipped = 0;
            for (Map<String, Object> row : rows) {
                for (String side : SIDES) {
                    if (truthy(row.get(side + "_host"))) {
                        skipped++;
                    }
                }
            }
            Map<String, Integer> offline = new LinkedHashMap<>();
            offline.put("probed", 0);
            offline.put("alive", 0);
            offline.put("dead", 0);
            offline.put("skipped", skipped);
            return offline;
        }

        List<CompletableFuture<ProbeResult>> tasks = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object rawJid = row.get("cluster_id");
            String jid = rawJid == null ? "" : String.valueOf(rawJid).strip();
            if (jid.isEmpty()) {
                continue;
            }
            for (String side : SIDES) {
                Object host = row.get(side + "_host");
                if (truthy(host)) {
                    tasks.add(CompletableFuture.supplyAsync(() -> probeOneSide(handler, jid, side, host),
                            probeExecutor));
                }
            }
        }

        Map<String, Integer> stats = new LinkedHashMap<>();
        stats.put("probed", 0);
        stats.put("alive", 0);
        stats.put("dead", 0);
        stats.put("skipped", 0);
        if (tasks.isEmpty()) {
            return stats;
        }

        for (CompletableFuture<ProbeResult> task : tasks) {
            ProbeResult item;
            try {
                item = task.get();
            } catch (ExecutionException | CompletionException exc) {
                Throwable cause = exc.getCause() == null ? exc : exc.getCause();
                LOG.warn("health_probe_task_failed error={}", cause.getMessage(), cause);
                continue;
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                LOG.warn("health_probe_task_failed error={}", "interrupted");
                break;
            }
            if (item.alive().isEmpty()) {
                stats.merge("skipped", 1, Integer::sum);
                continue;
            }
            stats.merge("probed", 1, Integer::sum);
            if (item.alive().get()) {
                stats.merge("alive", 1, Integer::sum);
            } else {
                stats.merge("dead", 1, Integer::sum);
            }
        }
        return stats;
    }

    /**
     * Periodic probe loop (keeps the original heartbeat scanner entry name so the app start-up can mount it).
     * Blocks until {@code stop} is counted down.
     *
     * <p>With Redis: every round first contends for the scan lock with {@code SET NX PX} (the TTL expires on its
     * own, no explicit release); the winning replica runs the round, the others skip it. Without Redis
     * ({@code redis == null}): scans without a lock (probing is idempotent, concurrency is harmless).
     *
     * @param stop stop signal ({@code asyncio.Event})
     * @param handler database handler
     * @param redis Redis template, or null when Redis is unavailable
     */
    public void runHeartbeatScanLoop(CountDownLatch stop, DbHandler handler, StringRedisTemplate redis) {
        int configured = settings.managerHeartbeatScanIntervalSeconds();
        int interval = Math.max(MIN_INTERVAL_SECONDS, configured != 0 ? configured : DEFAULT_INTERVAL_SECONDS);
        String owner = hostname();
        while (stop.getCount() > 0) {
            try {
                if (stop.await(interval, TimeUnit.SECONDS)) {
                    break;
                }
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                break;
            }
            runOneRound(handler, redis, owner);
        }
    }

    private void runOneRound(DbHandler handler, StringRedisTemplate redis, String owner) {
        try {
            if (redis != null) {
                Boolean acquired = redis.opsForValue().setIfAbsent(settings.redisKeyPrefix() + SCAN_LOCK_KEY,
                        owner, Duration.ofMillis(settings.scanLockTtlMs()));
                if (!Boolean.TRUE.equals(acquired)) {
                    LOG.info("scan lock held by another replica, skip this round");
                    return;
                }
            }
            Map<String, Integer> stats = scanInstanceHealthOnce(handler);
            if (stats.get("probed") != 0) {
                LOG.info("health_probe_scan probed={} alive={} dead={}", stats.get("probed"), stats.get("alive"),
                        stats.get("dead"));
            }
        } catch (RuntimeException exc) {
            // Mirrors Python "except Exception" at the loop boundary: one failed round never stops the loop.
            LOG.warn("health_probe_scan_failed error={}", exc.getMessage(), exc);
        }
    }

    /**
     * Starts {@link #runHeartbeatScanLoop} on a dedicated named thread (Python
     * {@code asyncio.create_task(run_heartbeat_scan_loop(...))}). No-op when already running.
     *
     * @param handler database handler
     * @param redis Redis template, or null when Redis is unavailable
     */
    public void start(DbHandler handler, StringRedisTemplate redis) {
        loopLock.lock();
        try {
            if (loopThread != null && loopThread.isAlive()) {
                return;
            }
            CountDownLatch stop = new CountDownLatch(1);
            Thread thread = new Thread(() -> runHeartbeatScanLoop(stop, handler, redis), "heartbeat-scan-loop");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, exc) -> LOG.warn("uncaught error in {}", t.getName(), exc));
            loopStop = stop;
            loopThread = thread;
            thread.start();
        } finally {
            loopLock.unlock();
        }
    }

    /** Signals the loop to stop and shuts the probe pool down. */
    @PreDestroy
    public void stop() {
        loopLock.lock();
        try {
            if (loopStop != null) {
                loopStop.countDown();
            }
            if (loopThread != null) {
                loopThread.interrupt();
            }
            loopThread = null;
            loopStop = null;
        } finally {
            loopLock.unlock();
        }
        probeExecutor.shutdownNow();
    }

    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException exc) {
            String env = System.getenv("HOSTNAME");
            return env == null || env.isEmpty() ? "localhost" : env;
        }
    }
}
