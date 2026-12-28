/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.skill.market;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The installations that run in the background. A job is visible to its owner only and is forgotten with the process.
 *
 * @since 2026-12-28
 */
final class SkillNetJobs implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SkillNetJobs.class);
    private static final int THREADS = 2;
    private static final int MAX_WAITING = 32;
    private static final int MAX_UNFINISHED_PER_OWNER = 4;

    private final ThreadPoolExecutor executor;
    private final int maxFinished;
    private final Map<String, Job> pending = new LinkedHashMap<>();
    private final Map<String, Job> finished = new LinkedHashMap<>();

    /**
     * Creates an empty list of jobs.
     *
     * @param maxFinished most finished jobs to remember
     */
    SkillNetJobs(int maxFinished) {
        this.maxFinished = maxFinished;
        this.executor = new ThreadPoolExecutor(THREADS, THREADS, 1, TimeUnit.MINUTES,
                new LinkedBlockingQueue<>(MAX_WAITING), runnable -> {
                    Thread thread = new Thread(runnable, "skillnet-install");
                    thread.setDaemon(true);
                    // The text is left out: it may come from a request with a credential.
                    thread.setUncaughtExceptionHandler((failed, error) -> log.error(
                            "SkillNet installation broke off, error={}", error.getClass().getName()));
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
    }

    /**
     * Starts a job.
     *
     * @param owner skills directory of the user
     * @param work returns the final answer
     * @return id of the job, empty when too many jobs wait or this owner has too many
     */
    Optional<String> submit(Path owner, Supplier<Map<String, Object>> work) {
        String id = UUID.randomUUID().toString().replace("-", "");
        synchronized (this) {
            if (pending.values().stream().filter(job -> job.owner().equals(owner)).count()
                    >= MAX_UNFINISHED_PER_OWNER) {
                return Optional.empty();
            }
            pending.put(id, new Job(owner, Map.of("success", true, "status", "pending")));
        }
        try {
            executor.execute(() -> run(id, owner, work));
            return Optional.of(id);
        } catch (RejectedExecutionException ignored) {
            // The caller tells the user; nothing was started.
            synchronized (this) {
                pending.remove(id);
            }
            return Optional.empty();
        }
    }

    private void run(String id, Path owner, Supplier<Map<String, Object>> work) {
        Map<String, Object> answer = new SkillNetFailure("installFailedFallback", "安装失败，请重试。", null).answer();
        try {
            answer = work.get();
        } finally {
            finish(id, new Job(owner, answer));
        }
    }

    private synchronized void finish(String id, Job job) {
        pending.remove(id);
        finished.put(id, job);
        Iterator<String> oldest = finished.keySet().iterator();
        while (finished.size() > maxFinished) {
            oldest.next();
            oldest.remove();
        }
    }

    /**
     * Returns the state of a job.
     *
     * @param owner skills directory of the user who asks
     * @param id id of the job
     * @return the answer, empty when the job is unknown or belongs to somebody else
     */
    synchronized Optional<Map<String, Object>> status(Path owner, String id) {
        Job job = pending.containsKey(id) ? pending.get(id) : finished.get(id);
        return job != null && job.owner().equals(owner) ? Optional.of(job.answer()) : Optional.empty();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    /** One installation with the answer to the question for its state. */
    private record Job(Path owner, Map<String, Object> answer) {
    }
}
