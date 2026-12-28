/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.enterprise.capabilities.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * How much space each tenant profile uses, with a background measurement (port of the Python usage cache and
 * reconciler).
 *
 * <p>A measurement walks the whole profile, so it is not made on the path of a chat request: the last result
 * is cached per profile, a request that wants the usage only marks the profile active, and the reconciler
 * measures the active profiles between requests. A caller that needs a current number asks for a
 * measurement itself.
 *
 * @since 2026-12-23
 */
public final class WorkspaceUsage implements AutoCloseable {
    /** Environment variable that overrides the pause between two measurement passes, in seconds. */
    public static final String RECONCILE_INTERVAL_ENVIRONMENT = "AGENT_WORKSPACE_QUOTA_RECONCILE_INTERVAL_SECONDS";

    /** Default pause between two measurement passes. */
    public static final Duration DEFAULT_RECONCILE_INTERVAL = Duration.ofSeconds(300);

    /** Most profiles one pass measures; the rest follow in the next pass. */
    static final int RECONCILE_BATCH = 8;

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceUsage.class);
    private static final AtomicInteger THREADS = new AtomicInteger();

    /** Where a measurement is reported: the identity a tenant resolves to. */
    @FunctionalInterface
    public interface Reporter {
        /**
         * Reports the usage of one identity.
         *
         * @param userId the user of the identity
         * @param groupId the group of the identity
         * @param botId the bot of the identity
         * @param usedBytes the bytes the profile uses
         */
        void report(String userId, String groupId, String botId, long usedBytes);
    }

    private final Map<Path, Entry> entries = new ConcurrentHashMap<>();
    private final Reporter reporter;
    private final ScheduledThreadPoolExecutor reconciler;

    /**
     * Creates the usage cache.
     *
     * @param reporter receives every measurement of a profile whose identity is known
     * @param interval the pause between two measurement passes; {@code null} or not positive turns the
     *                 reconciler off
     */
    public WorkspaceUsage(Reporter reporter, Duration interval) {
        this.reporter = reporter;
        if (interval == null || interval.isZero() || interval.isNegative()) {
            this.reconciler = null;
            return;
        }
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "workspace-usage-reconciler-" + THREADS.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.reconciler = new ScheduledThreadPoolExecutor(1, factory);
        this.reconciler.setRemoveOnCancelPolicy(true);
        this.reconciler.scheduleWithFixedDelay(this::reconcileQuietly, interval.toMillis(), interval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    /** The identity a tenant resolves to. */
    public record Identity(String userId, String groupId, String botId) {
    }

    /** The measurement of one profile; its fields are guarded by the entry's monitor. */
    private static final class Entry {
        private long usedBytes;
        private boolean hasValue;
        private long measuredAtNanos;
        private Identity identity;

        private synchronized void store(long used, long now) {
            usedBytes = Math.max(0, used);
            hasValue = true;
            measuredAtNanos = now;
        }

        private synchronized void activate(Identity tenant) {
            if (tenant != null) {
                identity = tenant;
            }
        }
    }

    /**
     * Reads the pause between two measurement passes from the environment.
     *
     * @param environment the environment variables
     * @return the pause, {@code null} when the variable turns the reconciler off; the default when the variable
     *         is absent or invalid
     */
    public static Duration reconcileInterval(Function<String, String> environment) {
        String raw = environment.apply(RECONCILE_INTERVAL_ENVIRONMENT);
        if (raw == null || raw.strip().isEmpty()) {
            return DEFAULT_RECONCILE_INTERVAL;
        }
        try {
            double seconds = Double.parseDouble(raw.strip());
            return seconds <= 0 ? null : Duration.ofMillis((long) (seconds * 1000));
        } catch (NumberFormatException error) {
            LOG.warn("[workspace.quota] invalid {}={}, using default {}", RECONCILE_INTERVAL_ENVIRONMENT, raw,
                    DEFAULT_RECONCILE_INTERVAL);
            return DEFAULT_RECONCILE_INTERVAL;
        }
    }

    /**
     * Returns the last measurement of a profile.
     *
     * @param profileRoot the root directory of the profile
     * @return the last measurement of a profile, {@code 0} when there is none
     */
    public long cached(Path profileRoot) {
        Entry entry = entries.get(key(profileRoot));
        if (entry == null) {
            return 0;
        }
        synchronized (entry) {
            return entry.hasValue ? entry.usedBytes : 0;
        }
    }

    /**
     * Tells whether a profile was measured at least once.
     *
     * @param profileRoot the root directory of the profile
     * @return whether a profile was measured at least once
     */
    public boolean hasValue(Path profileRoot) {
        Entry entry = entries.get(key(profileRoot));
        if (entry == null) {
            return false;
        }
        synchronized (entry) {
            return entry.hasValue;
        }
    }

    /**
     * Stores a measurement.
     *
     * @param profileRoot the profile directory
     * @param usedBytes the bytes the profile uses
     * @return the stored bytes, never negative
     */
    public long store(Path profileRoot, long usedBytes) {
        long stored = Math.max(0, usedBytes);
        entry(profileRoot).store(stored, System.nanoTime());
        return stored;
    }

    /**
     * Marks a profile as one that requests are served for, so the reconciler measures it.
     *
     * @param profileRoot the profile directory
     * @param identity the identity the profile resolves to, reported with every measurement
     */
    public void markActive(Path profileRoot, Identity identity) {
        entry(profileRoot).activate(identity);
    }

    /**
     * Measures a profile now and stores the result.
     *
     * @param profileRoot the profile directory
     * @return the bytes the profile uses
     */
    public long measure(Path profileRoot) {
        return store(profileRoot, new WorkspaceService(profileRoot).measureUsedBytes());
    }

    /**
     * Measures the active profiles that were measured least recently, at most {@link #RECONCILE_BATCH} of
     * them, and reports each measurement.
     *
     * @return how many profiles were measured
     */
    public int reconcile() {
        List<Map.Entry<Path, Entry>> targets = new ArrayList<>();
        for (Map.Entry<Path, Entry> entry : entries.entrySet()) {
            synchronized (entry.getValue()) {
                if (entry.getValue().identity != null) {
                    targets.add(Map.entry(entry.getKey(), entry.getValue()));
                }
            }
        }
        targets.sort(Comparator.comparingLong(entry -> measuredAt(entry.getValue())));
        int measured = 0;
        for (Map.Entry<Path, Entry> target : targets.subList(0, Math.min(RECONCILE_BATCH, targets.size()))) {
            long used;
            try {
                used = measure(target.getKey());
            } catch (RuntimeException error) {
                LOG.warn("[workspace.quota] reconcile failed root={}", target.getKey(), error);
                continue;
            }
            measured++;
            report(target.getKey(), target.getValue(), used);
        }
        return measured;
    }

    @Override
    public void close() {
        if (reconciler != null) {
            reconciler.shutdownNow();
        }
    }

    private void report(Path root, Entry entry, long used) {
        Identity identity;
        synchronized (entry) {
            identity = entry.identity;
        }
        try {
            reporter.report(identity.userId(), identity.groupId(), identity.botId(), used);
        } catch (RuntimeException error) {
            // The report is best effort: a gateway database that cannot be written does not stop the pass.
            LOG.warn("[workspace.quota] usage report skipped root={}: {}", root, error.getMessage());
        }
    }

    private void reconcileQuietly() {
        try {
            reconcile();
        } catch (RuntimeException error) {
            LOG.warn("[workspace.quota] usage reconciler pass failed: {}", error.getMessage());
        }
    }

    private static long measuredAt(Entry entry) {
        synchronized (entry) {
            return entry.measuredAtNanos;
        }
    }

    private Entry entry(Path profileRoot) {
        return entries.computeIfAbsent(key(profileRoot), ignored -> new Entry());
    }

    private static Path key(Path profileRoot) {
        return profileRoot.toAbsolutePath().normalize();
    }
}
