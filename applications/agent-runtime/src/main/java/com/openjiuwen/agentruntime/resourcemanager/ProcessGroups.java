/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Port of the POSIX process-group handling of agent_runtime/resource_manager/subprocess_client.py
 * ({@code Popen(preexec_fn=os.setsid)} and {@code os.killpg(os.getpgid(pid), sig)}).
 *
 * <p>{@link ProcessBuilder} cannot run code between fork and exec, so the child is started through the
 * {@code setsid} utility instead (util-linux on Linux; Busybox has one too). The JVM's children are never process
 * group leaders, so {@code setsid} calls {@code setsid(2)} and execs the command in the same process: the launched
 * pid is the session leader and its process group id equals its pid. The group is signalled with the
 * {@code kill} utility ({@code kill -TERM -- -<pgid>}), the closest available stand-in for {@code os.killpg}.
 *
 * <p>macOS ships no {@code setsid} binary, and minimal images may lack {@code kill}. Without {@code setsid} the
 * child stays in the runtime's process group and {@link Proc} falls back to signalling the child plus a snapshot of
 * its descendants ({@link ProcessHandle#descendants()}); a grandchild that already left the tree (daemonised) is
 * then not reached. Windows uses {@code taskkill /T} and never needs either tool.
 */
final class ProcessGroups {

    /** No process-group support: children share the runtime's group, termination walks the process tree. */
    static final ProcessGroups NONE = new ProcessGroups(Optional.empty(), Optional.empty());

    private static final Logger LOG = LoggerFactory.getLogger(ProcessGroups.class);

    /** Directories searched after {@code PATH} (Python {@code os.defpath} plus the sbin directories). */
    private static final List<String> SYSTEM_DIRS = List.of("/usr/bin", "/bin", "/usr/sbin", "/sbin");

    /** Upper bound for one {@code kill} helper process. */
    private static final long KILL_TIMEOUT_SECONDS = 5L;

    private final Optional<Path> setsid;
    private final Optional<Path> kill;

    /**
     * Creates the helper from explicit tool paths (tests inject stand-ins).
     *
     * @param setsid {@code setsid} executable, empty when unavailable
     * @param kill {@code kill} executable, empty when unavailable
     */
    ProcessGroups(Optional<Path> setsid, Optional<Path> kill) {
        this.setsid = setsid;
        this.kill = kill;
    }

    /**
     * Detects the tools on this host ({@link #NONE} on Windows).
     *
     * @return the detected support
     */
    static ProcessGroups detect() {
        if (Proc.isWindows()) {
            return NONE;
        }
        String path = System.getenv("PATH");
        return new ProcessGroups(findExecutable("setsid", path), findExecutable("kill", path));
    }

    /**
     * Finds an executable regular file named {@code name} on {@code pathEnv}, then in the system directories.
     *
     * @param name executable name
     * @param pathEnv {@code PATH} value, may be {@code null}
     * @return absolute path of the first match
     */
    static Optional<Path> findExecutable(String name, String pathEnv) {
        Set<String> dirs = new LinkedHashSet<>();
        if (pathEnv != null) {
            for (String dir : pathEnv.split(File.pathSeparator)) {
                if (!dir.isEmpty()) {
                    dirs.add(dir);
                }
            }
        }
        dirs.addAll(SYSTEM_DIRS);
        for (String dir : dirs) {
            Path candidate;
            try {
                candidate = Path.of(dir, name);
            } catch (InvalidPathException exc) {
                LOG.debug("skip invalid PATH entry {}: {}", dir, exc.getMessage());
                continue;
            }
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return Optional.of(candidate.toAbsolutePath());
            }
        }
        return Optional.empty();
    }

    /**
     * Whether children are started as leaders of a new session (Python {@code preexec_fn=os.setsid}).
     *
     * @return {@code true} when a {@code setsid} executable is available
     */
    boolean startsNewSession() {
        return setsid.isPresent();
    }

    /**
     * Whether the process group of a child can be signalled ({@code os.killpg}).
     *
     * @return {@code true} when both {@code setsid} and {@code kill} are available
     */
    boolean canSignalGroup() {
        return setsid.isPresent() && kill.isPresent();
    }

    /**
     * Prefixes the launch command with {@code setsid} when available.
     *
     * @param command child command
     * @return the command to hand to {@link ProcessBuilder}
     */
    List<String> wrap(List<String> command) {
        if (setsid.isEmpty()) {
            return command;
        }
        List<String> wrapped = new ArrayList<>(command.size() + 1);
        wrapped.add(setsid.get().toString());
        wrapped.addAll(command);
        return wrapped;
    }

    /**
     * Sends a signal to a whole process group ({@code os.killpg(pgid, sig)}).
     *
     * @param pgid process group id
     * @param signal signal name without the {@code SIG} prefix ({@code TERM}, {@code KILL})
     * @return {@code true} when {@code kill} reported success; {@code false} when the group is gone, the tool is
     *     missing, or it failed (Python's {@code ProcessLookupError} / {@code PermissionError})
     */
    boolean signalGroup(long pgid, String signal) {
        if (kill.isEmpty()) {
            return false;
        }
        ProcessBuilder builder = new ProcessBuilder(kill.get().toString(), "-" + signal, "--", "-" + pgid);
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        try {
            Process helper = builder.start();
            if (!helper.waitFor(KILL_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                helper.destroyForcibly();
                LOG.warn("kill -{} -{} did not finish within {}s", signal, pgid, KILL_TIMEOUT_SECONDS);
                return false;
            }
            int code = helper.exitValue();
            if (code != 0) {
                LOG.debug("kill -{} -{} exited with {}", signal, pgid, code);
            }
            return code == 0;
        } catch (IOException exc) {
            LOG.debug("kill -{} -{} could not run: {}", signal, pgid, exc.getMessage());
            return false;
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
