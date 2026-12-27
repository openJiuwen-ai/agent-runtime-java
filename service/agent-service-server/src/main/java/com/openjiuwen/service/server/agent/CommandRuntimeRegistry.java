/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the command runtimes of every agent of this process.
 *
 * <p>A {@link ManagedCommandRuntime} is confined to one directory: it starts every process there and binds only
 * that directory writable. The agent of a request works in the project directory of its session, so each agent
 * needs a runtime of its own, and runtimes of different sessions must stay apart. This registry creates them
 * on demand and keeps the process-wide view the instance needs on top of them: an interrupt terminates the
 * foreground commands of one session, and shutdown stops everything that is still running.
 *
 * <p>Runtimes are keyed by workspace and reference counted. One conversation is served by one request at a
 * time, so a runtime normally has one user; should a second agent be built for the same workspace before the
 * first is released, it shares the runtime and the runtime is closed when the last user releases it, which
 * also ends any background service still owned by it.
 *
 * @since 2026-12-19
 */
public final class CommandRuntimeRegistry implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(CommandRuntimeRegistry.class);

    /** Creates one runtime for a workspace directory. */
    @FunctionalInterface
    public interface RuntimeFactory {
        /**
         * Creates the runtime of one workspace.
         *
         * @param workspace the directory the runtime is confined to
         * @return the runtime
         */
        ManagedCommandRuntime create(Path workspace);
    }

    private final RuntimeFactory factory;
    private final Map<Path, Entry> runtimes = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private volatile boolean isClosed;

    /**
     * Creates the registry with the production runtime factory.
     */
    public CommandRuntimeRegistry() {
        this(workspace -> new ManagedCommandRuntime(workspace, Map.of()));
    }

    /**
     * Creates the registry with an explicit factory, for tests.
     *
     * @param factory creates the runtime of one workspace
     */
    public CommandRuntimeRegistry(RuntimeFactory factory) {
        this.factory = factory;
    }

    /**
     * Returns the runtime confined to a workspace, creating the directory and the runtime on first use.
     *
     * <p>The caller must pair every successful call with {@link #release(Path)} when its agent stops.
     *
     * @param workspace the directory the agent works in
     * @return the runtime of that directory
     * @throws IllegalStateException when the registry is closed or the directory cannot be created
     */
    public ManagedCommandRuntime acquire(Path workspace) {
        Path key = workspace.toAbsolutePath().normalize();
        synchronized (lifecycleLock) {
            if (isClosed) {
                throw new IllegalStateException("command runtime registry is closed");
            }
            Entry entry = runtimes.computeIfAbsent(key,
                    directory -> new Entry(factory.create(ensureDirectory(directory))));
            entry.users.incrementAndGet();
            return entry.runtime;
        }
    }

    /**
     * Releases a runtime acquired with {@link #acquire(Path)}. The runtime is closed when its last user has
     * released it, which also terminates any background service still owned by it.
     *
     * @param workspace the directory the runtime is confined to
     */
    public void release(Path workspace) {
        Path key = workspace.toAbsolutePath().normalize();
        Entry entry = runtimes.get(key);
        if (entry == null) {
            return;
        }
        if (entry.users.decrementAndGet() <= 0) {
            removeAndClose(key, entry);
        }
    }

    /**
     * Terminates the foreground commands every runtime started for a session.
     *
     * <p>Background services the session started explicitly are left alone; they end with the runtime when
     * the request releases it.
     *
     * @param sessionId the session whose commands are terminated
     */
    public void cancelActive(String sessionId) {
        runtimes.values().forEach(entry -> entry.runtime.cancelActive(sessionId));
    }

    /**
     * Closes every runtime, terminating every process they own.
     */
    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (isClosed) {
                return;
            }
            isClosed = true;
        }
        runtimes.forEach((key, entry) -> {
            if (runtimes.remove(key, entry)) {
                closeQuietly(entry.runtime);
            }
        });
    }

    private void removeAndClose(Path key, Entry entry) {
        if (runtimes.remove(key, entry)) {
            closeQuietly(entry.runtime);
        }
    }

    private static Path ensureDirectory(Path directory) {
        try {
            return Files.createDirectories(directory);
        } catch (IOException error) {
            throw new IllegalStateException("Cannot create directory " + directory + ": " + error.getMessage(),
                    error);
        }
    }

    private static void closeQuietly(ManagedCommandRuntime runtime) {
        try {
            runtime.close();
        } catch (RuntimeException error) {
            log.warn("Closing a command runtime failed: {}", error.getMessage());
        }
    }

    /** One runtime and the number of agents that currently hold it. */
    private static final class Entry {
        private final ManagedCommandRuntime runtime;
        private final AtomicInteger users = new AtomicInteger();

        private Entry(ManagedCommandRuntime runtime) {
            this.runtime = runtime;
        }
    }
}
