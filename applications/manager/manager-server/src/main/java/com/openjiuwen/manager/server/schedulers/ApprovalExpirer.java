/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.schedulers;

import com.openjiuwen.manager.server.core.approval.ApprovalService;
import com.openjiuwen.manager.server.infrastructure.Settings;
import com.openjiuwen.runtime.service.Bootstrap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Port of manager_server/schedulers/approval_expirer.py.
 *
 * <p>Periodic convergence: pending approval orders whose deadline has passed are set to {@code expired}.
 * Python runs {@code run_approval_expirer_loop(stop, handler, redis)} as an asyncio task created in the app
 * lifespan and cancelled on shutdown; here the loop is one named single-thread scheduler started and stopped by
 * {@link SmartLifecycle}. The first round runs immediately, then each round waits
 * {@link #SCAN_INTERVAL_SECONDS} after the previous one ends (Python {@code wait_for(stop.wait(), timeout)}).
 *
 * <p>When Redis is configured every round first takes a lock ({@code SET NX PX}) so that only one replica
 * executes the scan; without Redis (Python {@code redis is None}) every replica scans. Correctness between two
 * scans is still guaranteed by the conditional update in {@code act()}.
 *
 * @since 2026-12-18
 */
@Component
public class ApprovalExpirer implements SmartLifecycle {
    /** Expiry convergence interval in seconds. */
    public static final int SCAN_INTERVAL_SECONDS = 300;

    private static final Logger LOG = LoggerFactory.getLogger(ApprovalExpirer.class);

    private static final String SCAN_LOCK_KEY = "manager:approval:expire-lock";

    private static final long SCAN_LOCK_TTL_MS = 240_000L;

    private final ApprovalService service;

    private final Settings settings;

    private final ObjectProvider<StringRedisTemplate> redisProvider;

    private final String owner;

    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private ScheduledThreadPoolExecutor executor;

    private ScheduledFuture<?> task;

    /**
     * Creates the expirer.
     *
     * @param service approval order service
     * @param settings manager settings ({@code redis_key_prefix}, Redis connection fields)
     * @param redisProvider Redis template, used only when Redis is configured
     */
    public ApprovalExpirer(
            ApprovalService service,
            Settings settings,
            ObjectProvider<StringRedisTemplate> redisProvider) {
        this.service = service;
        this.settings = settings;
        this.redisProvider = redisProvider;
        this.owner = hostname();
    }

    /**
     * Starts the periodic scan (Python {@code asyncio.create_task(run_approval_expirer_loop(...))}).
     */
    @Override
    public void start() {
        lifecycleLock.lock();
        try {
            if (executor != null) {
                return;
            }
            ThreadFactory factory = runnable -> {
                Thread thread = new Thread(runnable, "approval-expirer");
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler(
                        (t, exc) -> LOG.error("approval_expirer_thread_crashed error={}", exc.toString()));
                return thread;
            };
            executor = new ScheduledThreadPoolExecutor(1, factory);
            executor.setRemoveOnCancelPolicy(true);
            task = executor.scheduleWithFixedDelay(this::runRound, 0L, SCAN_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Stops the scan (Python {@code stop.set()} then {@code expire_task.cancel()}).
     */
    @Override
    public void stop() {
        lifecycleLock.lock();
        try {
            if (executor == null) {
                return;
            }
            if (task != null) {
                task.cancel(true);
            }
            executor.shutdownNow();
            task = null;
            executor = null;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * Returns whether the scan is scheduled.
     *
     * @return {@code true} between {@link #start()} and {@link #stop()}
     */
    @Override
    public boolean isRunning() {
        lifecycleLock.lock();
        try {
            return executor != null;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * One loop iteration of Python {@code run_approval_expirer_loop}: take the replica lock when Redis is
     * available, then expire overdue orders. Failures are logged and the loop continues.
     */
    void runRound() {
        try {
            Optional<StringRedisTemplate> redis = redis();
            if (redis.isPresent() && !acquireLock(redis.get())) {
                LOG.info("approval expire lock held by another replica, skip this round");
            } else {
                Number expired = service.expireOverdueOrders();
                if (expired != null && expired.longValue() != 0L) {
                    LOG.info("approval_orders_expired count={}", expired);
                }
            }
        } catch (RuntimeException exc) {
            // Mirrors Python `except Exception`: one failed round must not stop the background loop.
            LOG.warn("approval_expirer_failed error={}", String.valueOf(exc.getMessage()));
        }
    }

    private boolean acquireLock(StringRedisTemplate redis) {
        Boolean acquired = redis.opsForValue().setIfAbsent(
                settings.redisKeyPrefix() + SCAN_LOCK_KEY, owner, Duration.ofMillis(SCAN_LOCK_TTL_MS));
        return Boolean.TRUE.equals(acquired);
    }

    /**
     * Python passes {@code build_redis_client(settings)}, which is {@code None} when Redis is not configured.
     */
    private Optional<StringRedisTemplate> redis() {
        if (!Bootstrap.shouldBootstrapRedis(Bootstrap.coerceConfig(settings.serviceConfigFields()))) {
            return Optional.empty();
        }
        return Optional.ofNullable(redisProvider.getIfAvailable());
    }

    /**
     * Python {@code socket.gethostname()}: used as the lock owner value.
     */
    private static String hostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException exc) {
            LOG.debug("hostname lookup failed, falling back to environment: {}", exc.getMessage());
            String env = System.getenv("HOSTNAME");
            if (env == null || env.isBlank()) {
                env = System.getenv("COMPUTERNAME");
            }
            return env == null || env.isBlank() ? "localhost" : env;
        }
    }
}
