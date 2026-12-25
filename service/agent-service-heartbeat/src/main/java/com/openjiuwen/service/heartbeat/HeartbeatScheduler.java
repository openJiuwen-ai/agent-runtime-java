/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Heartbeat scheduler translated from Python {@code HeartbeatSchedulerService}.
 *
 * <p>Supports interval/cron/once schedules, skip/queue/replace concurrency
 * policies, max_runs completion, run_now, cancel and session deletion policy.</p>
 *
 * @since 0.1.6
 */
public class HeartbeatScheduler implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(HeartbeatScheduler.class);
    private static final DateTimeFormatter OFFSET_FORMAT = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    private final HeartbeatJobStore store;
    private final HeartbeatExecutionClient executionClient;
    private final HeartbeatProperties properties;
    private final Clock clock;
    private final Map<String, Boolean> cancelIntents = new java.util.concurrent.ConcurrentHashMap<>();
    private ScheduledThreadPoolExecutor tickExecutor;
    private volatile boolean running;

    /**
     * Creates the scheduler.
     *
     * @param store heartbeat job store
     * @param executionClient session execution client
     * @param properties heartbeat properties
     * @param clock clock
     */
    public HeartbeatScheduler(HeartbeatJobStore store, HeartbeatExecutionClient executionClient,
            HeartbeatProperties properties, Clock clock) {
        this.store = store;
        this.executionClient = executionClient;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public void start() {
        if (running) {
            return;
        }
        running = true;
        AtomicInteger counter = new AtomicInteger();
        tickExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "heartbeat-tick-" + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) ->
                    LOG.error("heartbeat tick thread failed thread={}", source.getName(), error));
            return thread;
        });
        tickExecutor.setRemoveOnCancelPolicy(true);
        tickExecutor.scheduleWithFixedDelay(this::tickSafely, properties.getTickMs(),
                Math.max(50L, properties.getTickMs()), TimeUnit.MILLISECONDS);
    }

    @Override
    public void stop() {
        running = false;
        if (tickExecutor != null) {
            tickExecutor.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * Returns current time in epoch seconds.
     *
     * @return epoch seconds
     */
    public double nowSeconds() {
        return clock.millis() / 1000.0;
    }

    /**
     * Computes the next run timestamp from a base time without backfilling.
     *
     * @param job heartbeat job
     * @param baseTs base epoch seconds
     * @return next epoch seconds or null when none
     */
    public Double computeNextRun(HeartbeatJob job, double baseTs) {
        HeartbeatSchedule schedule = job.getSchedule();
        if (HeartbeatSchedule.ONCE.equals(schedule.type())) {
            Double runAt = schedule.runAt();
            return runAt != null && runAt > baseTs ? runAt : null;
        }
        if (HeartbeatSchedule.INTERVAL.equals(schedule.type())) {
            int interval = schedule.intervalSeconds() == null ? 60 : schedule.intervalSeconds();
            return baseTs + Math.max(60, interval);
        }
        if (HeartbeatSchedule.CRON.equals(schedule.type())) {
            String tzName = schedule.timezone() != null && !schedule.timezone().isBlank()
                    ? schedule.timezone() : job.getTimezone();
            try {
                StandardCronExpression expression = StandardCronExpression.parse(schedule.cronExpr());
                Optional<Instant> next = expression.nextFireTime(
                        Instant.ofEpochMilli((long) (baseTs * 1000.0)), ZoneId.of(tzName));
                return next.map(instant -> instant.toEpochMilli() / 1000.0).orElse(null);
            } catch (CronExpressionException | java.time.DateTimeException exception) {
                LOG.warn("heartbeat cron next run failed job={} expr={}", job.getId(), schedule.cronExpr(),
                        exception);
                return null;
            }
        }
        throw new IllegalArgumentException("unsupported schedule type: " + schedule.type());
    }

    /**
     * Previews the next run times.
     *
     * @param job heartbeat job
     * @param count requested count, clamped 1..50
     * @return preview entries with {@code run_at} and {@code iso}
     */
    public List<Map<String, Object>> previewNextRuns(HeartbeatJob job, int count) {
        int limit = Math.max(1, Math.min(count, 50));
        List<Map<String, Object>> out = new ArrayList<>();
        double now = nowSeconds();
        if (HeartbeatSchedule.ONCE.equals(job.getSchedule().type())) {
            Double runAt = job.getSchedule().runAt();
            if (runAt != null && runAt >= now) {
                out.add(formatPreview(runAt, job.getTimezone()));
            }
            return out;
        }
        double base = now;
        for (int i = 0; i < limit; i++) {
            Double next = computeNextRun(job, base);
            if (next == null) {
                break;
            }
            String tz = HeartbeatSchedule.CRON.equals(job.getSchedule().type())
                    ? job.getSchedule().timezone() : job.getTimezone();
            out.add(formatPreview(next, tz));
            base = next;
        }
        return out;
    }

    /**
     * Processes one scheduler tick. Exposed for deterministic tests.
     *
     * @return number of jobs started
     */
    public int tickOnce() {
        double now = nowSeconds();
        List<HeartbeatJob> jobs = store.listJobs();
        int started = 0;
        for (HeartbeatJob job : jobs) {
            if (!job.isSchedulable() || job.getNextRunAt() == null || job.getNextRunAt() > now) {
                continue;
            }
            String runId = newRunId(job, now);
            String decision = startRun(job.getId(), runId, now, "scheduler", false);
            if ("started".equals(decision) || "replace".equals(decision)) {
                started++;
            }
        }
        return started;
    }

    /**
     * Triggers a job immediately.
     *
     * @param jobId job id
     * @param reschedule whether to recompute next run on completion
     * @return Python-compatible run_now result map
     */
    public Map<String, Object> triggerRunNow(String jobId, boolean reschedule) {
        double now = nowSeconds();
        synchronized (store) {
            HeartbeatJob job = store.getJob(jobId)
                    .orElseThrow(() -> HeartbeatException.notFound("job not found"));
            if (HeartbeatJob.STATUS_COMPLETED.equals(job.getStatus())
                    || (job.getMaxRuns() != null && job.getRunCount() >= job.getMaxRuns())) {
                return runNowResult(false, "", job.getSessionId(), "job_completed");
            }
        }
        String runId = newRunId(store.getJob(jobId).orElseThrow(), now);
        HeartbeatJob job = store.getJob(jobId).orElseThrow();
        String decision = startRun(jobId, runId, now, "run_now", reschedule);
        if ("started".equals(decision) || "replace".equals(decision)) {
            return runNowResult(true, runId, job.getSessionId(), null);
        }
        if ("queued".equals(decision)) {
            Map<String, Object> result = runNowResult(true, runId, job.getSessionId(), null);
            result.put("queued", true);
            return result;
        }
        if ("coalesced".equals(decision) || "replace_pending".equals(decision)) {
            Map<String, Object> result = runNowResult(false, "", job.getSessionId(),
                    "coalesced".equals(decision) ? "already_queued" : "replacement_pending");
            result.put("queued", true);
            HeartbeatJob current = store.getJob(jobId).orElse(null);
            if (current != null && current.getRunState().getQueuedRunId() != null) {
                result.put("run_id", current.getRunState().getQueuedRunId());
            }
            return result;
        }
        if ("cancel_failed".equals(decision)) {
            return runNowResult(false, runId, job.getSessionId(), "replacement_cancel_failed");
        }
        if ("completed".equals(decision)) {
            return runNowResult(false, "", job.getSessionId(), "job_completed");
        }
        return runNowResult(false, runId, job.getSessionId(), "previous_run_active");
    }

    /**
     * Cancels the active run and optionally pauses future scheduling.
     *
     * @param jobId job id
     * @param pauseSchedule whether to disable the job
     * @return cancel result map
     */
    public Map<String, Object> cancelRun(String jobId, boolean pauseSchedule) {
        synchronized (store) {
            HeartbeatJob job = store.getJob(jobId)
                    .orElseThrow(() -> HeartbeatException.notFound("job not found"));
            if (pauseSchedule) {
                job.setEnabled(false);
                if (!job.isTerminal()) {
                    job.setStatus(HeartbeatJob.STATUS_DISABLED);
                    job.setNextRunAt(null);
                }
                job.setUpdatedAt(nowSeconds());
                store.putJob(job);
            }
            String runId = job.getRunState().getCurrentRunId();
            if (runId == null && job.isTerminal()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("job_id", jobId);
                result.put("cancelled_run_id", null);
                result.put("cancel_status", "idle");
                result.put("paused", false);
                result.put("reason", "job_terminal");
                return result;
            }
            String cancelledRunId = null;
            String cancelStatus = "idle";
            String cancelError = null;
            if (runId != null) {
                cancelIntents.put(runId, pauseSchedule);
                try {
                    boolean accepted = executionClient.cancel(runId);
                    if (accepted) {
                        cancelStatus = "cancelled";
                    } else if (executionClient.isSessionBusy(job.getSessionId())) {
                        cancelStatus = "failed";
                        cancelError = "heartbeat execution still active after cancellation timeout";
                    } else {
                        cancelStatus = "not_found";
                        cancelError = "exact AgentServer heartbeat execution was not found";
                    }
                    if (!"failed".equals(cancelStatus)) {
                        onRunFinished(jobId, runId, "cancelled", null, pauseSchedule, false);
                    }
                } finally {
                    cancelIntents.remove(runId);
                }
                job = store.getJob(jobId).orElse(job);
                job.getRunState().setLastCancelStatus(cancelStatus);
                job.getRunState().setLastCancelError(cancelError);
                job.setUpdatedAt(nowSeconds());
                store.putJob(job);
                cancelledRunId = runId;
            }
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("job_id", jobId);
            result.put("cancelled_run_id", cancelledRunId);
            result.put("cancel_status", cancelStatus);
            result.put("paused", pauseSchedule);
            return result;
        }
    }

    /**
     * Applies session_deleted_policy to all jobs bound to a deleted session.
     *
     * @param sessionId deleted session id
     */
    public void onSessionDeleted(String sessionId) {
        synchronized (store) {
            double now = nowSeconds();
            for (HeartbeatJob job : store.listJobs()) {
                if (!sessionId.equals(job.getSessionId()) || job.isTerminal()) {
                    continue;
                }
                if ("completed".equals(job.getSessionDeletedPolicy())) {
                    job.setStatus(HeartbeatJob.STATUS_COMPLETED);
                } else {
                    job.setStatus(HeartbeatJob.STATUS_DISABLED);
                }
                job.setEnabled(false);
                job.setNextRunAt(null);
                job.setUpdatedAt(now);
                store.putJob(job);
                LOG.info("session {} deleted, applied policy={} to job={}",
                        sessionId, job.getSessionDeletedPolicy(), job.getId());
            }
        }
    }

    /**
     * Completes a run and applies max_runs / once / queued work semantics.
     *
     * @param jobId job id
     * @param runId run id
     * @param outcome succeeded, failed, cancelled or skipped
     * @param error optional error
     * @param pauseSchedule pause scheduling after run
     * @param consumeQueue promote a queued run when possible
     * @return true when the run matched
     */
    public boolean onRunFinished(String jobId, String runId, String outcome, String error,
            boolean pauseSchedule, boolean consumeQueue) {
        HeartbeatJob promoted = null;
        String promotedRunId = null;
        boolean promote = false;
        boolean matched;
        synchronized (store) {
            HeartbeatJob job = store.getJob(jobId).orElse(null);
            if (job == null) {
                return false;
            }
            if (!runId.equals(job.getRunState().getCurrentRunId())) {
                matched = false;
                if (consumeQueue && job.getRunState().getCurrentRunId() == null
                        && job.getRunState().getQueuedRunId() != null && !job.isTerminal()) {
                    promote = true;
                }
            } else {
                matched = true;
                double now = nowSeconds();
                String normalized = normalizeOutcome(outcome);
                Boolean pauseIntent = cancelIntents.get(runId);
                if ("cancelled".equals(normalized) && pauseIntent != null) {
                    pauseSchedule = pauseIntent;
                    consumeQueue = false;
                }
                boolean completedAttempt = "succeeded".equals(normalized) || "failed".equals(normalized);
                int nextCount = job.getRunCount() + (completedAttempt ? 1 : 0);
                boolean terminal = completedAttempt && (HeartbeatSchedule.ONCE.equals(job.getSchedule().type())
                        || (job.getMaxRuns() != null && nextCount >= job.getMaxRuns()));
                Double nextRunAt = job.getNextRunAt();
                if ("scheduler".equals(job.getRunState().getCurrentTrigger())) {
                    nextRunAt = job.getNextRunAt();
                } else if (job.getRunState().isCurrentReschedule()) {
                    nextRunAt = computeNextRun(job, now);
                }
                HeartbeatRunState state = job.getRunState();
                state.setLastRunStatus(normalized);
                state.setLastError(error);
                state.setCurrentRunId(null);
                state.setCurrentRunStartedAt(null);
                state.setCurrentTrigger(null);
                state.setCurrentReschedule(false);
                job.setRunCount(nextCount);
                job.setUpdatedAt(now);
                if (pauseSchedule || !job.isEnabled()) {
                    job.setStatus(HeartbeatJob.STATUS_DISABLED);
                    job.setEnabled(false);
                    job.setNextRunAt(null);
                } else if (terminal) {
                    job.setStatus(HeartbeatJob.STATUS_COMPLETED);
                    job.setEnabled(false);
                    job.setNextRunAt(null);
                } else {
                    if (nextRunAt == null) {
                        nextRunAt = computeNextRun(job, now);
                    }
                    if (nextRunAt == null) {
                        job.setStatus(HeartbeatJob.STATUS_COMPLETED);
                        job.setEnabled(false);
                        job.setNextRunAt(null);
                    } else {
                        job.setStatus(HeartbeatJob.STATUS_SCHEDULED);
                        job.setNextRunAt(nextRunAt);
                    }
                }
                store.putJob(job);
                if (consumeQueue && !job.isTerminal() && job.getRunState().getQueuedRunId() != null) {
                    promote = true;
                }
            }
            if (promote) {
                HeartbeatJob candidate = store.getJob(jobId).orElse(null);
                if (candidate != null && !candidate.isTerminal() && candidate.isEnabled()
                        && candidate.getRunState().getCurrentRunId() == null
                        && candidate.getRunState().getQueuedRunId() != null) {
                    promotedRunId = candidate.getRunState().getQueuedRunId();
                    boolean resched = candidate.getRunState().isQueuedReschedule();
                    candidate.getRunState().setQueuedRunId(null);
                    candidate.getRunState().setQueuedTrigger(null);
                    candidate.getRunState().setQueuedReschedule(false);
                    store.putJob(candidate);
                    promoted = candidate;
                    promote = resched;
                }
            }
        }
        if (promoted != null && promotedRunId != null) {
            startRun(promoted.getId(), promotedRunId, nowSeconds(), "scheduler", promote);
        }
        return matched;
    }

    private String startRun(String jobId, String runId, double now, String trigger, boolean reschedule) {
        HeartbeatJob job;
        String decision;
        boolean shouldDispatch = false;
        synchronized (store) {
            job = store.getJob(jobId).orElse(null);
            if (job == null) {
                return "missing";
            }
            String active = job.getRunState().getCurrentRunId();
            boolean busy = active != null || executionClient.isSessionBusy(job.getSessionId());
            if (busy) {
                String policy = job.getConcurrencyPolicy();
                if ("queue".equals(policy)) {
                    if (job.getRunState().getQueuedRunId() != null) {
                        return "coalesced";
                    }
                    job.getRunState().setQueuedRunId(runId);
                    job.getRunState().setQueuedTrigger(trigger);
                    job.getRunState().setQueuedReschedule(reschedule);
                    job.setUpdatedAt(now);
                    store.putJob(job);
                    return "queued";
                }
                if ("replace".equals(policy)) {
                    if (active == null) {
                        return "previous_run_active";
                    }
                    if (!executionClient.cancel(active)) {
                        return "cancel_failed";
                    }
                    job.getRunState().setCurrentRunId(null);
                    job.getRunState().setCurrentRunStartedAt(null);
                    job.setUpdatedAt(now);
                    store.putJob(job);
                    decision = "replace";
                } else {
                    // skip policy: record skip and reschedule periodic jobs.
                    if ("scheduler".equals(trigger)) {
                        job.getRunState().setSkippedCount(job.getRunState().getSkippedCount() + 1);
                        job.getRunState().setLastRunStatus("skipped");
                        Double next = computeNextRun(job, now);
                        if (next == null) {
                            job.setStatus(HeartbeatJob.STATUS_COMPLETED);
                            job.setEnabled(false);
                            job.setNextRunAt(null);
                        } else {
                            job.setNextRunAt(next);
                        }
                        job.setUpdatedAt(now);
                        store.putJob(job);
                    }
                    return "skip";
                }
            } else {
                decision = "started";
            }
            if (!"started".equals(decision) && !"replace".equals(decision)) {
                return decision;
            }
            job.getRunState().setCurrentRunId(runId);
            job.getRunState().setCurrentRunStartedAt(now);
            job.getRunState().setCurrentTrigger(trigger);
            job.getRunState().setCurrentReschedule(reschedule);
            job.setLastRunAt(now);
            job.setStatus(HeartbeatJob.STATUS_RUNNING);
            job.setUpdatedAt(now);
            if (HeartbeatSchedule.ONCE.equals(job.getSchedule().type())) {
                job.setNextRunAt(null);
            } else {
                Double next = computeNextRun(job, now);
                if (next != null) {
                    job.setNextRunAt(next);
                }
            }
            store.putJob(job);
            shouldDispatch = true;
        }
        if (shouldDispatch) {
            HeartbeatExecutionRequest request = new HeartbeatExecutionRequest(runId, job.getId(),
                    job.getChannelId(), job.getSessionId(), job.getPrompt(), trigger, reschedule,
                    properties.getExecutionTimeoutSeconds());
            String finalJobId = job.getId();
            String finalRunId = runId;
            executionClient.dispatch(request, (finishedRunId, outcome, error) ->
                    onRunFinished(finalJobId, finishedRunId, outcome, error, false, true));
        }
        return decision;
    }

    private void tickSafely() {
        if (!running) {
            return;
        }
        try {
            tickOnce();
        } catch (HeartbeatException | IllegalStateException exception) {
            LOG.error("heartbeat tick failed", exception);
        }
    }

    private String newRunId(HeartbeatJob job, double now) {
        return "hb_run_" + job.getId() + "_" + (long) (now * 1000.0);
    }

    private static String normalizeOutcome(String outcome) {
        if (outcome == null) {
            return "failed";
        }
        return switch (outcome) {
            case "succeeded", "failed", "cancelled", "skipped" -> outcome;
            default -> "failed";
        };
    }

    private static Map<String, Object> formatPreview(double ts, String timezone) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("run_at", ts);
        String iso = "";
        try {
            iso = ZonedDateTime.ofInstant(Instant.ofEpochMilli((long) (ts * 1000.0)), ZoneId.of(timezone))
                    .format(OFFSET_FORMAT);
        } catch (java.time.DateTimeException exception) {
            LOG.debug("heartbeat preview timezone invalid tz={}", timezone, exception);
        }
        item.put("iso", iso);
        return item;
    }

    private static Map<String, Object> runNowResult(boolean accepted, String runId, String sessionId,
            String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", accepted);
        result.put("run_id", runId);
        result.put("session_id", sessionId);
        if (reason != null) {
            result.put("reason", reason);
        }
        return result;
    }
}
