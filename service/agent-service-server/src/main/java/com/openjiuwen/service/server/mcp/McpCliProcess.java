/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.mcp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A running program of a connector package with its output. Programs still running when the server stops are ended.
 *
 * @since 2026-12-28
 */
final class McpCliProcess {
    private static final Logger log = LoggerFactory.getLogger(McpCliProcess.class);

    /** Kept characters of each output; the rest is read and dropped, so that the program does not block. */
    private static final int OUTPUT_LIMIT = 256 * 1024;
    private static final Duration GRACE = Duration.ofSeconds(2);

    /** Time the readers get for the rest of the output. A child that keeps the pipe open must not hold the answer. */
    private static final Duration DRAIN = Duration.ofMillis(500);
    private static final int MAX_THREADS = 64;

    private static final Set<McpCliProcess> RUNNING = ConcurrentHashMap.newKeySet();
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();
    private static final ThreadPoolExecutor THREADS = new ThreadPoolExecutor(0, MAX_THREADS, 10, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> {
        Thread thread = new Thread(task, "mcp-cli-" + THREAD_IDS.incrementAndGet());
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((failed, error) -> log.error(
                "Thread of a connector program failed, thread={}", failed.getName(), error));
        return thread;
    }, new ThreadPoolExecutor.AbortPolicy());
    private static volatile boolean isStopping;

    static {
        Thread shutdown = THREADS.getThreadFactory().newThread(McpCliProcess::endAll);
        shutdown.setName("mcp-cli-shutdown");
        shutdown.setDaemon(false);
        Runtime.getRuntime().addShutdownHook(shutdown);
    }

    private final Process process;
    private final CountDownLatch readers;
    private final StringBuilder output = new StringBuilder();
    private final StringBuilder errors = new StringBuilder();

    private McpCliProcess(Process process, boolean hasErrors) {
        this.process = process;
        this.readers = new CountDownLatch(hasErrors ? 2 : 1);
    }

    /**
     * Starts a program. Its input is empty.
     *
     * @param arguments file of the program and its arguments
     * @param environment its whole environment
     * @param isMerged whether error output belongs to the normal output, in the order in which it was written
     * @return the running program
     * @throws IOException when it cannot start
     */
    static McpCliProcess start(List<String> arguments, Map<String, String> environment, boolean isMerged)
            throws IOException {
        ProcessBuilder builder = new ProcessBuilder(arguments).redirectErrorStream(isMerged);
        builder.environment().clear();
        builder.environment().putAll(environment);
        McpCliProcess result = new McpCliProcess(builder.start(), !isMerged);
        RUNNING.add(result);
        result.process.onExit().thenRun(() -> RUNNING.remove(result));
        try {
            result.process.getOutputStream().close();
        } catch (IOException e) {
            // The program has ended already without reading its input.
            log.debug("Input of a connector program was closed before", e);
        }
        try {
            result.read(result.process.getInputStream(), result.output);
            if (!isMerged) {
                result.read(result.process.getErrorStream(), result.errors);
            }
        } catch (RejectedExecutionException e) {
            result.end(Duration.ZERO);
            throw new IOException("too many connector programs are running", e);
        }
        if (isStopping) {
            result.end(Duration.ZERO);
        }
        return result;
    }

    private void read(InputStream stream, StringBuilder target) {
        THREADS.execute(() -> {
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                char[] buffer = new char[4096];
                for (int count = reader.read(buffer); count >= 0; count = reader.read(buffer)) {
                    synchronized (target) {
                        target.append(buffer, 0, Math.min(count, OUTPUT_LIMIT - target.length()));
                    }
                }
            } catch (IOException e) {
                log.debug("Output of a connector program closed while reading");
            } finally {
                readers.countDown();
            }
        });
    }

    /**
     * Waits for the end of the program.
     *
     * @param time longest time to wait
     * @return true when it has ended
     * @throws InterruptedException when the thread is interrupted; the program goes on
     */
    boolean waitFor(Duration time) throws InterruptedException {
        return process.waitFor(time.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Waits a short time for the rest of the output.
     *
     * @throws InterruptedException when the thread is interrupted while it waits
     */
    void waitForOutput() throws InterruptedException {
        readers.await(DRAIN.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Ends the program when it runs longer than a time. Returns at once.
     *
     * @param time longest time
     * @param name package name for the log
     */
    void limit(Duration time, String name) {
        try {
            THREADS.execute(() -> {
                try {
                    if (!waitFor(time)) {
                        log.warn("Login of a connector program ended after the longest time, package={}", name);
                        end();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        } catch (RejectedExecutionException e) {
            log.warn("Login of a connector program ended, too many programs are running, package={}", name);
            end();
        }
    }

    /**
     * Ends the program and the programs it started; one that does not react is killed.
     */
    void end() {
        end(GRACE);
    }

    private void end(Duration grace) {
        // Listed before the end of the parent: its children cannot be found through it afterwards.
        List<ProcessHandle> tree = new ArrayList<>(process.descendants().toList());
        tree.add(process.toHandle());
        if (!grace.isZero()) {
            tree.forEach(ProcessHandle::destroy);
            try {
                long deadline = System.nanoTime() + grace.toNanos();
                while (tree.stream().anyMatch(ProcessHandle::isAlive) && System.nanoTime() < deadline) {
                    TimeUnit.MILLISECONDS.sleep(20);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        tree.addAll(process.descendants().toList());
        tree.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    private static void endAll() {
        isStopping = true;
        RUNNING.forEach(running -> running.end(Duration.ZERO));
    }

    /**
     * Tells whether the program is still running.
     *
     * @return whether the program runs
     */
    boolean isRunning() {
        return process.isAlive();
    }

    /**
     * Returns the exit code of the program.
     *
     * @return the exit code; only valid after the end
     */
    int exitCode() {
        return process.exitValue();
    }

    /**
     * Returns what the program has written.
     *
     * @return normal output and, below it, error output so far; white space at the end is kept
     */
    String text() {
        String below = copy(errors);
        return below.isEmpty() ? copy(output) : copy(output) + "\n" + below;
    }

    private static String copy(StringBuilder source) {
        synchronized (source) {
            return source.toString();
        }
    }
}
