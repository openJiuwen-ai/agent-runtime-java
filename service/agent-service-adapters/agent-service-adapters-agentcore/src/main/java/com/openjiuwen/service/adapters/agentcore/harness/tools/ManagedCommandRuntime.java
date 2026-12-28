/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.tools;

import com.openjiuwen.service.adapters.agentcore.harness.event.SensitiveDataFilter;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns sandboxed foreground commands and background services for one Agent runtime.
 *
 * <p>Migrated from the private repository's {@code jiuwenswarm-agents} module, {@code agents/tools} package.
 * Every command runs through bubblewrap, which is only available on Linux; without it the command tools
 * report {@link IllegalStateException} instead of running a process on the host.
 *
 * @since 2026-12-21
 */
public final class ManagedCommandRuntime implements AutoCloseable {
    /** Default per-stream output capture limit. */
    static final int DEFAULT_OUTPUT_LIMIT = 100_000;

    /** Largest per-stream output capture limit. */
    static final int MAX_OUTPUT_LIMIT = 1_000_000;

    /** Foreground timeout when the caller does not supply one. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(2);

    /** Time a terminated process gets to exit before it is killed forcibly. */
    static final Duration STOP_GRACE = Duration.ofSeconds(2);
    private static final int MAX_MANAGED_PROCESSES = 16;

    private static final List<String> READ_ONLY_SYSTEM_PATHS = List.of(
            "/usr", "/bin", "/sbin", "/lib", "/lib64", "/etc");
    private static final List<String> SENSITIVE_ENV_MARKERS = List.of(
            "TOKEN", "SECRET", "PASSWORD", "PASSWD", "CREDENTIAL", "PRIVATE_KEY", "API_KEY",
            "AUTHORIZATION");
    private static final List<String> READ_ONLY_RUNTIME_ENV = List.of(
            "JAVA_HOME", "JIUWENSWARM_JAVA_HOME", "JIUWENSWARM_RUNTIME_DIR", "NODE_HOME",
            "MAVEN_HOME", "M2_HOME", "GRADLE_HOME");

    private final Path workspaceRoot;
    private final Path bubblewrap;
    private final Map<String, String> sourceEnvironment;
    private final List<Path> readOnlyRuntimePaths;
    private final Map<String, ManagedProcess> processes = new ConcurrentHashMap<>();
    private final ExecutorService outputWorkers;
    private final Clock clock;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycleLock = new Object();

    /**
     * Create a process owner confined to an existing canonical project directory.
     *
     * @param workspaceRoot the canonical directory every process works in
     * @param environment the environment variables every process is started with
     */
    public ManagedCommandRuntime(Path workspaceRoot, Map<String, String> environment) {
        this(workspaceRoot, environment, Clock.systemUTC(), locateBubblewrap());
    }

    ManagedCommandRuntime(Path workspaceRoot, Map<String, String> environment, Clock clock, Path bubblewrap) {
        this.workspaceRoot = canonicalDirectory(workspaceRoot, "workspaceRoot");
        this.sourceEnvironment = environment == null ? Map.of() : Map.copyOf(environment);
        this.readOnlyRuntimePaths = resolveReadOnlyRuntimePaths(this.sourceEnvironment, this.workspaceRoot);
        this.clock = Objects.requireNonNull(clock, "clock");
        this.bubblewrap = Objects.requireNonNull(bubblewrap, "bubblewrap").toAbsolutePath().normalize();
        AtomicInteger workerIds = new AtomicInteger();
        int workerCount = MAX_MANAGED_PROCESSES * 2;
        this.outputWorkers = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(workerCount), runnable -> {
            Thread thread = new Thread(runnable, "harness-command-output-" + workerIds.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Execute one command synchronously with timeout and cancellation tracking.
     *
     * @param sessionId the session that owns the command
     * @param command the command that is executed
     * @param timeout the time the command may run before it is terminated
     * @param outputLimit the maximum number of output characters that is kept
     * @param writablePaths the paths the command may write to
     * @return the result of the command, including its exit state and bounded output
     */
    public CommandResult execute(String sessionId, String command, Duration timeout, int outputLimit,
            List<String> writablePaths) {
        requireOpen();
        Duration effectiveTimeout = boundedTimeout(timeout);
        ManagedProcess managed = startProcess(owner(sessionId), command, outputLimit, writablePaths, false);
        boolean isFinished;
        try {
            isFinished = managed.process.waitFor(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            managed.cancelled.set(true);
            terminateTree(managed.process, STOP_GRACE);
            return finish(managed, false, true);
        }
        if (!isFinished) {
            managed.timedOut.set(true);
            terminateTree(managed.process, STOP_GRACE);
        }
        return finish(managed, managed.timedOut.get(), managed.cancelled.get());
    }

    /**
     * Start a background service and return an opaque managed handle, never a PID.
     *
     * @param sessionId the session that owns the service
     * @param command the command that starts the service
     * @param outputLimit the maximum number of output characters that is kept
     * @param writablePaths the paths the service may write to
     * @return the initial state of the service, including the opaque handle that identifies it
     */
    public CommandResult start(String sessionId, String command, int outputLimit, List<String> writablePaths) {
        requireOpen();
        ManagedProcess managed = startProcess(owner(sessionId), command, outputLimit, writablePaths, true);
        return snapshot(managed, false, false);
    }

    /**
     * Return the latest state and bounded output for an owned process.
     *
     * @param sessionId the session that owns the process
     * @param handleId the opaque handle of the process
     * @return the latest state and bounded output of the process
     */
    public CommandResult status(String sessionId, String handleId) {
        ManagedProcess managed = owned(owner(sessionId), handleId);
        if (!managed.process.isAlive()) {
            return finish(managed, managed.timedOut.get(), managed.cancelled.get());
        }
        return snapshot(managed, false, false);
    }

    /**
     * Stop an owned background service and all of its descendants.
     *
     * @param sessionId the session that owns the service
     * @param handleId the opaque handle of the service
     * @return the final state of the service
     */
    public CommandResult stop(String sessionId, String handleId) {
        ManagedProcess managed = owned(owner(sessionId), handleId);
        if (managed.process.isAlive()) {
            managed.cancelled.set(true);
            terminateTree(managed.process, STOP_GRACE);
        }
        return finish(managed, false, managed.cancelled.get());
    }

    /**
     * Cancel foreground commands for the interrupted Agent turn without stopping explicit services.
     *
     * @param sessionId the session whose foreground commands are cancelled
     */
    public void cancelActive(String sessionId) {
        activeProcesses(sessionId).forEach(process -> {
            process.cancelled.set(true);
            terminateTree(process.process, STOP_GRACE);
        });
    }

    /**
     * Whether the session still owns a live foreground command that an interrupt would cancel.
     *
     * @param sessionId the session that is checked
     * @return {@code true} when the session still owns a live foreground command
     */
    public boolean hasActive(String sessionId) {
        return !activeProcesses(sessionId).isEmpty();
    }

    private List<ManagedProcess> activeProcesses(String sessionId) {
        String owner = owner(sessionId);
        return processes.values().stream()
                .filter(process -> process.ownerId.equals(owner))
                .filter(process -> !process.isBackground && process.process.isAlive())
                .toList();
    }

    /**
     * Stop every owned process and release output workers.
     */
    @Override
    public void close() {
        List<ManagedProcess> owned;
        synchronized (lifecycleLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            owned = processes.values().stream()
                    .sorted(Comparator.comparing(ManagedProcess::startedAt).reversed()).toList();
            processes.clear();
        }
        owned.forEach(process -> {
            process.cancelled.set(true);
            terminateTree(process.process, STOP_GRACE);
        });
        outputWorkers.shutdownNow();
    }

    /**
     * Returns the project root used for every process working directory.
     *
     * @return project root used for every process working directory
     */
    public Path workspaceRoot() {
        return workspaceRoot;
    }

    private ManagedProcess startProcess(String ownerId, String command, int outputLimit,
            List<String> writablePaths, boolean isBackground) {
        synchronized (lifecycleLock) {
            return startProcessLocked(ownerId, command, outputLimit, writablePaths, isBackground);
        }
    }

    private ManagedProcess startProcessLocked(String ownerId, String command, int outputLimit,
            List<String> writablePaths, boolean isBackground) {
        requireOpen();
        String prohibited = CommandRiskClassifier.prohibitedReason(command);
        if (!prohibited.isEmpty()) {
            throw new IllegalArgumentException(prohibited);
        }
        List<Path> externalWrites = resolveWritablePaths(writablePaths);
        processes.entrySet().removeIf(entry -> entry.getValue().isBackground
                && entry.getValue().finished.get() && !entry.getValue().process.isAlive());
        if (processes.size() >= MAX_MANAGED_PROCESSES) {
            throw new IllegalStateException("command runtime process limit reached");
        }
        ensureRuntimeHome();
        ProcessBuilder builder = new ProcessBuilder(sandboxCommand(command, externalWrites));
        builder.directory(workspaceRoot.toFile());
        Map<String, String> environment = builder.environment();
        environment.clear();
        environment.putAll(safeEnvironment());
        Process process = null;
        try {
            Process startedProcess = builder.start();
            process = startedProcess;
            String handleId = UUID.randomUUID().toString();
            int boundedOutputLimit = Math.max(1_024, Math.min(MAX_OUTPUT_LIMIT, outputLimit));
            BoundedOutput stdout = new BoundedOutput(boundedOutputLimit);
            BoundedOutput stderr = new BoundedOutput(boundedOutputLimit);
            ManagedProcess managed = new ManagedProcess(handleId, ownerId, startedProcess, isBackground,
                    clock.instant(), stdout, stderr, new AtomicBoolean(), new AtomicBoolean(), new AtomicBoolean());
            managed.stdoutFuture = CompletableFuture.runAsync(
                    () -> stdout.read(startedProcess.getInputStream()), outputWorkers);
            managed.stderrFuture = CompletableFuture.runAsync(
                    () -> stderr.read(startedProcess.getErrorStream()), outputWorkers);
            processes.put(handleId, managed);
            if (isBackground) {
                startedProcess.onExit().thenRun(() -> finish(managed, false, managed.cancelled.get()));
            }
            return managed;
        } catch (IOException error) {
            throw new IllegalStateException("sandboxed command could not start", error);
        } catch (RuntimeException | Error error) {
            if (process != null) {
                terminateTree(process, STOP_GRACE);
            }
            throw error;
        }
    }

    private CommandResult finish(ManagedProcess managed, boolean isTimedOut, boolean isCancelled) {
        synchronized (managed) {
            if (managed.finished.compareAndSet(false, true)) {
                managed.finishedAt = clock.instant();
                joinOutput(managed.stdoutFuture);
                joinOutput(managed.stderrFuture);
            }
            CommandResult result = snapshot(managed, managed.timedOut.get() || isTimedOut,
                    managed.cancelled.get() || isCancelled);
            if (!managed.isBackground) {
                processes.remove(managed.handleId, managed);
            }
            return result;
        }
    }

    private CommandResult snapshot(ManagedProcess managed, boolean isTimedOut, boolean isCancelled) {
        boolean isRunning = managed.process.isAlive();
        Integer exitCode = isRunning ? null : managed.process.exitValue();
        String state = isRunning ? "running" : isCancelled ? "cancelled" : isTimedOut ? "timed_out" : "exited";
        return new CommandResult(managed.handleId, state, exitCode,
                sanitizeOutput(managed.stdout.value()), sanitizeOutput(managed.stderr.value()),
                managed.stdout.truncated() || managed.stderr.truncated(), isTimedOut, isCancelled,
                managed.startedAt, managed.finishedAt);
    }

    List<String> sandboxCommand(String command, List<Path> writablePaths) {
        List<String> arguments = new ArrayList<>();
        arguments.add(bubblewrap.toString());
        arguments.addAll(List.of("--die-with-parent", "--unshare-all", "--share-net", "--new-session",
                "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp"));
        for (String value : READ_ONLY_SYSTEM_PATHS) {
            Path path = Path.of(value);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                arguments.add("--ro-bind");
                arguments.add(value);
                arguments.add(value);
            }
        }
        for (Path path : readOnlyRuntimePaths) {
            addVirtualParents(arguments, path);
            arguments.addAll(List.of("--ro-bind", path.toString(), path.toString()));
        }
        addVirtualParents(arguments, workspaceRoot);
        arguments.addAll(List.of("--bind", workspaceRoot.toString(), workspaceRoot.toString()));
        for (Path writablePath : writablePaths) {
            addVirtualParents(arguments, writablePath);
            arguments.addAll(List.of("--bind", writablePath.toString(), writablePath.toString()));
        }
        arguments.addAll(List.of("--chdir", workspaceRoot.toString(), "/bin/bash", "--noprofile", "--norc",
                "-lc", command));
        return arguments;
    }

    private List<Path> resolveWritablePaths(List<String> writablePaths) {
        if (writablePaths == null || writablePaths.isEmpty()) {
            return List.of();
        }
        if (writablePaths.size() > 8) {
            throw new IllegalArgumentException("writable_paths supports at most 8 entries");
        }
        List<Path> result = new ArrayList<>();
        for (String raw : writablePaths) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("writable_paths entries must be absolute existing paths");
            }
            Path candidate = Path.of(raw).toAbsolutePath().normalize();
            try {
                Path real = candidate.toRealPath();
                if (real.startsWith(workspaceRoot)) {
                    continue;
                }
                if (real.getParent() == null || workspaceRoot.startsWith(real)) {
                    throw new IllegalArgumentException("writable_paths entries must not expose broad host roots");
                }
                if (Files.isSymbolicLink(candidate)) {
                    throw new IllegalArgumentException("symbolic links cannot be writable_paths entries");
                }
                result.add(real);
            } catch (IOException | SecurityException error) {
                throw new IllegalArgumentException("writable_paths entries must be existing resolvable paths", error);
            }
        }
        return result.stream().distinct().toList();
    }

    private Map<String, String> safeEnvironment() {
        Map<String, String> result = new LinkedHashMap<>();
        sourceEnvironment.forEach((key, value) -> {
            String upper = key.toUpperCase(Locale.ROOT);
            if (SENSITIVE_ENV_MARKERS.stream().noneMatch(upper::contains)) {
                result.put(key, value);
            }
        });
        Path runtime = workspaceRoot.resolve(".jiuwenswarm-runtime");
        result.put("HOME", runtime.resolve("home").toString());
        result.put("XDG_CACHE_HOME", runtime.resolve("cache").toString());
        result.put("PIP_CACHE_DIR", runtime.resolve("cache/pip").toString());
        result.put("NPM_CONFIG_CACHE", runtime.resolve("cache/npm").toString());
        result.put("TMPDIR", "/tmp");
        result.putIfAbsent("PATH", "/usr/local/bin:/usr/bin:/bin");
        return result;
    }

    private static List<Path> resolveReadOnlyRuntimePaths(Map<String, String> environment, Path workspace) {
        Set<Path> result = new LinkedHashSet<>();
        for (String key : READ_ONLY_RUNTIME_ENV) {
            String raw = environment.get(key);
            if (raw == null || raw.isBlank()) {
                continue;
            }
            try {
                Path real = Path.of(raw).toAbsolutePath().normalize().toRealPath();
                if (!Files.isDirectory(real, LinkOption.NOFOLLOW_LINKS) || workspace.startsWith(real)
                        || real.startsWith(workspace) || real.getParent() == null
                        || READ_ONLY_SYSTEM_PATHS.stream().map(Path::of).anyMatch(real::startsWith)) {
                    continue;
                }
                result.add(real);
            } catch (IOException | SecurityException ignored) {
                // Invalid optional runtime hints do not prevent system toolchains from running.
            }
        }
        return List.copyOf(result);
    }

    private String sanitizeOutput(String output) {
        String sanitized = SensitiveDataFilter.sanitize(output);
        for (Map.Entry<String, String> entry : sourceEnvironment.entrySet()) {
            String upper = entry.getKey().toUpperCase(Locale.ROOT);
            String value = entry.getValue();
            if (value != null && value.length() >= 6
                    && SENSITIVE_ENV_MARKERS.stream().anyMatch(upper::contains)) {
                sanitized = sanitized.replace(value, "******");
            }
        }
        return sanitized;
    }

    private void ensureRuntimeHome() {
        try {
            Files.createDirectories(workspaceRoot.resolve(".jiuwenswarm-runtime/home"));
            Files.createDirectories(workspaceRoot.resolve(".jiuwenswarm-runtime/cache"));
        } catch (IOException error) {
            throw new IllegalStateException("project command runtime directories could not be created", error);
        }
    }

    private ManagedProcess owned(String ownerId, String handleId) {
        if (handleId == null || handleId.isBlank()) {
            throw new IllegalArgumentException("handle_id is required");
        }
        ManagedProcess managed = processes.get(handleId.strip());
        if (managed == null || !managed.ownerId.equals(ownerId)) {
            throw new IllegalArgumentException("managed process handle is unknown or already released");
        }
        return managed;
    }

    private static String owner(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("command session id is required");
        }
        return sessionId;
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IllegalStateException("command runtime is closed");
        }
        if (!Files.isExecutable(bubblewrap)) {
            throw new IllegalStateException("bubblewrap is required for confined command execution");
        }
    }

    private static Path canonicalDirectory(Path path, String field) {
        if (path == null) {
            throw new IllegalArgumentException(field + " is required");
        }
        try {
            Path normalized = path.toAbsolutePath().normalize();
            if (Files.isSymbolicLink(normalized) || !Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException(field + " must be an existing normal directory");
            }
            return normalized.toRealPath();
        } catch (IOException | SecurityException error) {
            throw new IllegalArgumentException(field + " cannot be resolved", error);
        }
    }

    private static Duration boundedTimeout(Duration timeout) {
        Duration value = timeout == null ? DEFAULT_TIMEOUT : timeout;
        if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofMinutes(30)) > 0) {
            throw new IllegalArgumentException("timeout must be between 1 millisecond and 30 minutes");
        }
        return value;
    }

    private static Path locateBubblewrap() {
        for (String candidate : List.of("/usr/bin/bwrap", "/bin/bwrap")) {
            Path path = Path.of(candidate);
            if (Files.isExecutable(path)) {
                return path;
            }
        }
        return Path.of("/usr/bin/bwrap");
    }

    private static void addVirtualParents(List<String> arguments, Path target) {
        Path current = target.toAbsolutePath().normalize().getRoot();
        for (Path component : target.toAbsolutePath().normalize()) {
            current = current.resolve(component);
            if (!current.equals(target)) {
                arguments.add("--dir");
                arguments.add(current.toString());
            }
        }
    }

    private static void terminateTree(Process process, Duration grace) {
        List<ProcessHandle> descendants = process.descendants()
                .sorted(Comparator.comparingLong(ProcessHandle::pid).reversed()).toList();
        descendants.forEach(ProcessHandle::destroy);
        process.destroy();
        waitFor(process, grace);
        descendants.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
        if (process.isAlive()) {
            process.destroyForcibly();
            waitFor(process, grace);
        }
    }

    private static void waitFor(Process process, Duration duration) {
        try {
            process.waitFor(duration.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinOutput(CompletableFuture<Void> future) {
        if (future == null) {
            return;
        }
        try {
            future.get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            future.cancel(true);
        }
    }

    /** Safe process result exposed by command tools. */
    public record CommandResult(String handleId, String state, Integer exitCode, String stdout, String stderr,
            boolean isOutputTruncated, boolean isTimedOut, boolean isCancelled, Instant startedAt, Instant finishedAt) {
        /**
         * Convert to stable JSON-compatible snake-case keys.
         *
         * @return the command result as a map with stable JSON-compatible snake-case keys
         */
        public Map<String, Object> toMap() {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("handle_id", handleId);
            result.put("state", state);
            result.put("exit_code", exitCode);
            result.put("stdout", stdout);
            result.put("stderr", stderr);
            result.put("output_truncated", isOutputTruncated);
            result.put("timed_out", isTimedOut);
            result.put("cancelled", isCancelled);
            result.put("started_at", startedAt == null ? null : startedAt.toString());
            result.put("finished_at", finishedAt == null ? null : finishedAt.toString());
            return result;
        }
    }

    private static final class ManagedProcess {
        private final String handleId;
        private final String ownerId;
        private final Process process;
        private final boolean isBackground;
        private final Instant startedAt;
        private final BoundedOutput stdout;
        private final BoundedOutput stderr;
        private final AtomicBoolean timedOut;
        private final AtomicBoolean cancelled;
        private final AtomicBoolean finished;
        private volatile CompletableFuture<Void> stdoutFuture;
        private volatile CompletableFuture<Void> stderrFuture;
        private volatile Instant finishedAt;

        private ManagedProcess(String handleId, String ownerId, Process process, boolean isBackground,
                Instant startedAt, BoundedOutput stdout, BoundedOutput stderr, AtomicBoolean timedOut,
                AtomicBoolean cancelled, AtomicBoolean finished) {
            this.handleId = handleId;
            this.ownerId = ownerId;
            this.process = process;
            this.isBackground = isBackground;
            this.startedAt = startedAt;
            this.stdout = stdout;
            this.stderr = stderr;
            this.timedOut = timedOut;
            this.cancelled = cancelled;
            this.finished = finished;
        }

        private Instant startedAt() {
            return startedAt;
        }
    }

    private static final class BoundedOutput {
        private final int limit;
        private final StringBuilder value = new StringBuilder();
        private boolean isTruncated;

        private BoundedOutput(int limit) {
            this.limit = limit;
        }

        private void read(InputStream stream) {
            try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                char[] buffer = new char[4_096];
                int count;
                while ((count = reader.read(buffer)) >= 0) {
                    append(buffer, count);
                }
            } catch (IOException ignored) {
                // Process termination commonly closes its pipes while output workers drain.
            }
        }

        private synchronized void append(char[] chars, int count) {
            int remaining = limit - value.length();
            if (remaining > 0) {
                value.append(chars, 0, Math.min(count, remaining));
            }
            if (count > remaining) {
                isTruncated = true;
            }
        }

        private synchronized String value() {
            return value.toString();
        }

        private synchronized boolean truncated() {
            return isTruncated;
        }
    }
}
