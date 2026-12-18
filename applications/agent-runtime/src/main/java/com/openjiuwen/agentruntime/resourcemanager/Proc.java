/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of agent_runtime/resource_manager/subprocess_client.py {@code _Proc}.
 *
 * <p>Local bookkeeping of one launched AgentServer process.
 *
 * <p>POSIX termination follows Python when {@link ProcessGroups} can signal process groups (the child was started
 * through {@code setsid}): SIGTERM to the whole group, wait up to 10 s for the leader, then SIGKILL to the group
 * (the leader alone when that fails). Without that support (macOS has no {@code setsid} binary) the child plus a
 * snapshot of its descendants is signalled instead; see {@link ProcessGroups}.
 */
final class Proc {

    private static final Logger LOG = LoggerFactory.getLogger(Proc.class);

    /** Wait for the process to exit after SIGTERM before SIGKILL (Python {@code proc.wait(timeout=10)}). */
    private static final Duration TERM_GRACE = Duration.ofSeconds(10L);

    /** Highest standard POSIX signal number; a JVM exit value of {@code 128 + n} up to this is a signal death. */
    private static final int MAX_STANDARD_SIGNAL = 31;

    /** Offset the JDK adds to the signal number of a signal-terminated child ({@code 0x80 + WTERMSIG}). */
    private static final int SIGNAL_EXIT_OFFSET = 128;

    /** Upper bound for the Windows {@code taskkill} helper process (Python waits without a bound). */
    private static final long TASKKILL_TIMEOUT_SECONDS = 30L;

    private final Process popen;
    private final String namespace;
    private final int ssePort;
    private final String healthPath;
    private final Path workspace;
    private final Path logFile;
    private final double createdAt;
    private final ProcessGroups groups;
    private final Duration termGrace;

    /**
     * Creates the book entry of a process started through {@link ProcessGroups#wrap(List)}.
     *
     * @param popen the process
     * @param location namespace, port, health path, workspace and log file of the Pod
     * @param createdAt creation time in epoch seconds
     * @param groups process-group support the process was started with
     */
    Proc(Process popen, Location location, double createdAt, ProcessGroups groups) {
        this(popen, location, createdAt, groups, TERM_GRACE);
    }

    /**
     * Full constructor; tests shorten the SIGTERM grace period.
     *
     * @param popen the process
     * @param location namespace, port, health path, workspace and log file of the Pod
     * @param createdAt creation time in epoch seconds
     * @param groups process-group support the process was started with
     * @param termGrace wait between SIGTERM and SIGKILL (Python {@code proc.wait(timeout=10)})
     */
    Proc(Process popen, Location location, double createdAt, ProcessGroups groups, Duration termGrace) {
        this.popen = popen;
        this.namespace = location.namespace();
        this.ssePort = location.ssePort();
        this.healthPath = location.healthPath();
        this.workspace = location.workspace();
        this.logFile = location.logFile();
        this.createdAt = createdAt;
        this.groups = groups;
        this.termGrace = termGrace;
    }

    /**
     * Where a Pod process lives: namespace, SSE port, health path, workspace and log file.
     *
     * @param namespace namespace
     * @param ssePort actual SSE port
     * @param healthPath health path of the main container
     * @param workspace per-Pod workspace
     * @param logFile per-Pod log file
     */
    record Location(String namespace, int ssePort, String healthPath, Path workspace, Path logFile) {
    }

    Process popen() {
        return popen;
    }

    String namespace() {
        return namespace;
    }

    int ssePort() {
        return ssePort;
    }

    String healthPath() {
        return healthPath;
    }

    Path workspace() {
        return workspace;
    }

    Path logFile() {
        return logFile;
    }

    double createdAt() {
        return createdAt;
    }

    long pid() {
        return popen.pid();
    }

    /**
     * Whether the process is still running (Python {@code popen.poll() is None}).
     *
     * @return {@code true} while alive
     */
    boolean alive() {
        return popen.isAlive();
    }

    /**
     * Exit code of a finished process (Python {@code popen.poll()} / {@code returncode}).
     *
     * @return exit code as text, {@code "None"} while still running; a signal death reads {@code -<signal>}
     */
    String exitCodeText() {
        if (popen.isAlive()) {
            return "None";
        }
        return exitCodeText(popen.exitValue(), isWindows());
    }

    /**
     * Python {@code Popen.returncode} text for a JVM exit value.
     *
     * <p>Python reports a child killed by signal {@code N} as {@code -N}; the JDK reports {@code 128 + N}
     * ({@code 0x80 + WTERMSIG}). On POSIX an exit value from 129 to 159 (standard signals 1..31) is therefore shown
     * as the negative signal number, so a SIGTERM death reads {@code -15} and an OOM kill {@code -9} as in Python.
     * A child that really exits with such a status (for example {@code exit 143}) cannot be told apart and is shown
     * the same way; real Python exits use small codes, so this is the faithful choice for the AgentServer child.
     *
     * @param exitValue JVM exit value
     * @param windows whether the host is Windows (no signal mapping there)
     * @return exit code text
     */
    static String exitCodeText(int exitValue, boolean windows) {
        if (!windows && exitValue > SIGNAL_EXIT_OFFSET && exitValue <= SIGNAL_EXIT_OFFSET + MAX_STANDARD_SIGNAL) {
            return String.valueOf(-(exitValue - SIGNAL_EXIT_OFFSET));
        }
        return String.valueOf(exitValue);
    }

    /**
     * Terminates the process. Windows: {@code taskkill /F /T}. POSIX with process-group support (Python
     * {@code os.killpg}): SIGTERM to the group, wait up to 10 s for the leader, then SIGKILL to the group, or to the
     * leader alone when the group signal fails (Python {@code proc.kill()}). POSIX without it: the same sequence on
     * the leader plus a snapshot of its descendants.
     */
    void terminate() {
        if (!popen.isAlive()) {
            return;
        }
        if (isWindows()) {
            terminateWindows();
            return;
        }
        if (groups.canSignalGroup()) {
            terminateGroup();
            return;
        }
        terminateTree();
    }

    /**
     * Python {@code killpg(getpgid(pid), SIGTERM)}, {@code wait(10)}, {@code killpg(..., SIGKILL)}. The child was
     * started through {@code setsid}, which made it the leader of its own group, so the group id is its pid.
     */
    private void terminateGroup() {
        long pgid = popen.pid();
        if (!groups.signalGroup(pgid, "TERM") && popen.isAlive()) {
            // The group could not be signalled although the leader lives (the kill tool is unusable, which
            // Python's in-process killpg never is): fall back to the process tree so nothing is left running.
            LOG.warn("process group signal failed, terminating the process tree instead: pid={}", pgid);
            terminateTree();
            return;
        }
        if (!awaitExit()) {
            if (!groups.signalGroup(pgid, "KILL")) {
                popen.destroyForcibly();
            }
        }
    }

    /**
     * Fallback without process groups: the tree is resolved through {@link ProcessHandle#descendants()} (snapshot
     * taken before the leader dies, since orphans are re-parented and drop out of the tree).
     */
    private void terminateTree() {
        Set<ProcessHandle> tree = new LinkedHashSet<>();
        tree.add(popen.toHandle());
        tree.addAll(popen.toHandle().descendants().collect(Collectors.toList()));
        for (ProcessHandle handle : tree) {
            // destroy() is SIGTERM on POSIX; an already-gone handle is a no-op (ProcessLookupError in Python).
            handle.destroy();
        }
        if (!awaitExit()) {
            tree.addAll(popen.toHandle().descendants().collect(Collectors.toList()));
            List<ProcessHandle> remaining = new ArrayList<>(tree);
            for (ProcessHandle handle : remaining) {
                // destroyForcibly() is SIGKILL on POSIX.
                handle.destroyForcibly();
            }
        }
    }

    /** Python {@code proc.wait(timeout=10)}; an interrupt counts as a timeout and keeps the interrupt flag. */
    private boolean awaitExit() {
        try {
            return popen.waitFor(termGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void terminateWindows() {
        String systemRoot = System.getenv("SYSTEMROOT");
        if (systemRoot == null) {
            systemRoot = "C:\\Windows";
        }
        String taskkill = Path.of(systemRoot, "System32", "taskkill.exe").toString();
        ProcessBuilder builder = new ProcessBuilder(taskkill, "/F", "/T", "/PID", String.valueOf(popen.pid()));
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        try {
            Process killer = builder.start();
            if (!killer.waitFor(TASKKILL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                killer.destroyForcibly();
                LOG.warn("taskkill did not finish within {}s: pid={}", TASKKILL_TIMEOUT_SECONDS, popen.pid());
            }
        } catch (IOException exc) {
            throw new UncheckedIOException("taskkill failed for pid " + popen.pid(), exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            popen.destroyForcibly();
        }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
