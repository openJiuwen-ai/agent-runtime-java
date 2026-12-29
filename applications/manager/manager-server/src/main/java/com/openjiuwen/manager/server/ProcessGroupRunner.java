/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of manager_server/start_services.py (class {@code ProcessGroupRunner}).
 *
 * <p>Starts every planned child process, waits until the first one exits (its exit code becomes the launcher's
 * exit code), then terminates the others: SIGTERM, up to 8 seconds of grace, then SIGKILL.
 *
 * @since 2026-12-18
 */
public class ProcessGroupRunner {
    /** Exit code when there is nothing to launch. */
    public static final int NOTHING_TO_LAUNCH = 2;

    /** Exit code after an interrupt (SIGINT/SIGTERM, Python {@code KeyboardInterrupt}). */
    public static final int INTERRUPTED = 130;

    private static final Logger LOG = LoggerFactory.getLogger("claw-manager-launcher");

    private static final long POLL_MILLIS = 500;

    private static final long SHUTDOWN_GRACE_MILLIS = 8000;

    private static final long SHUTDOWN_POLL_MILLIS = 200;

    private final List<ServiceLaunchPlan> plan;

    private final Map<String, Process> children = new LinkedHashMap<>();

    /**
     * Creates the runner.
     *
     * @param plan services to launch, in order
     */
    public ProcessGroupRunner(List<ServiceLaunchPlan> plan) {
        this.plan = List.copyOf(plan);
    }

    /**
     * Launches the plan and blocks until a child exits or the thread is interrupted; always shuts the remaining
     * children down.
     *
     * @return exit code: the first stopped child's code, {@value #NOTHING_TO_LAUNCH} for an empty plan,
     *     {@value #INTERRUPTED} when interrupted
     */
    public int runUntilExit() {
        if (plan.isEmpty()) {
            LOG.warn("nothing to launch");
            return NOTHING_TO_LAUNCH;
        }
        try {
            for (ServiceLaunchPlan item : plan) {
                LOG.info("exec {}: {}", item.key(), String.join(" ", item.argv()));
                try {
                    Process process = new ProcessBuilder(item.argv()).inheritIO().start();
                    synchronized (children) {
                        children.put(item.key(), process);
                    }
                } catch (IOException ex) {
                    throw new UncheckedIOException("cannot start " + item.key(), ex);
                }
            }
            while (true) {
                Thread.sleep(POLL_MILLIS);
                synchronized (children) {
                    for (Map.Entry<String, Process> entry : children.entrySet()) {
                        Process proc = entry.getValue();
                        if (!proc.isAlive()) {
                            int rc = proc.exitValue();
                            LOG.warn("{} stopped (rc={})", entry.getKey(), rc);
                            return rc;
                        }
                    }
                }
            }
        } catch (InterruptedException ex) {
            LOG.info("interrupted");
            Thread.currentThread().interrupt();
            return INTERRUPTED;
        } finally {
            shutdown();
        }
    }

    /**
     * Terminates the children still alive: SIGTERM, wait up to 8 seconds, then SIGKILL the rest.
     */
    public void shutdown() {
        Map<String, Process> snapshot;
        synchronized (children) {
            snapshot = new LinkedHashMap<>(children);
        }
        for (Map.Entry<String, Process> entry : snapshot.entrySet()) {
            Process proc = entry.getValue();
            if (!proc.isAlive()) {
                continue;
            }
            LOG.info("SIGTERM -> {} (pid={})", entry.getKey(), proc.pid());
            proc.destroy();
        }

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_GRACE_MILLIS);
        while (System.nanoTime() < deadline) {
            if (snapshot.values().stream().noneMatch(Process::isAlive)) {
                return;
            }
            try {
                Thread.sleep(SHUTDOWN_POLL_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        for (Map.Entry<String, Process> entry : snapshot.entrySet()) {
            Process proc = entry.getValue();
            if (proc.isAlive()) {
                LOG.warn("SIGKILL -> {} (pid={})", entry.getKey(), proc.pid());
                proc.destroyForcibly();
            }
        }
    }
}
