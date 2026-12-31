/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.heartbeat;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.math.BigDecimal;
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
import java.util.concurrent.Executors;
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
    private volatile boolean isRunning;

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
        if (isRunning) {
            return;
        }
        isRunning = true;
        AtomicInteger counter = new AtomicInteger();
        tickExecutor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("heartbeat-tick-" + counter.incrementAndGet());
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
        isRunning = false;
        if (tickExecutor != null) {
            tickExecutor.shutdownNow();
        }
    }

    @Override
    public boolean isRunning() {
        return isRunning;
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
        Double result;
        if (HeartbeatSchedule.ONCE.equals(schedule.type())) {
            Double runAt = schedule.runAt();
            result = null;
            if (runAt != null && runAt > baseTs) {
                result = runAt;
            }
        } else if (HeartbeatSchedule.INTERVAL.equals(schedule.type())) {
            int interval = schedule.intervalSeconds() == null ? 60 : schedule.intervalSeconds();
            result = baseTs + Math.max(60, interval);
        } else if (HeartbeatSchedule.CRON.equals(schedule.type())) {
            String tzName = schedule.timezone() != null && !schedule.timezone().isBlank()
                    ? schedule.timezone() : job.getTimezone();
            result = null;
            try {
                StandardCronExpression expression = StandardCronExpression.parse(schedule.cronExpr());
                Optional<Instant> next = expression.nextFireTime(
                        Instant.ofEpochMilli(epochMillis(baseTs)), ZoneId.of(tzName));
                if (next.isPresent()) {
                    result = next.get().toEpochMilli() / 1000.0;
                }
            } catch (CronExpressionException | java.time.DateTimeException exception) {
                LOG.warn("heartbeat cron next run failed job={} expr={}", job.getId(), schedule.cronExpr(),
                        exception);
            }
        } else {
            throw new IllegalArgumentException("unsupported schedule type: " + schedule.type());
        }
        return result;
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
     * @param shouldReschedule whether to recompute next run on completion
     * @return Python-compatible run_now result map
     */
    public Map<String, Object> triggerRunNow(String jobId, boolean shouldReschedule) {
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
        String decision = startRun(jobId, runId, now, "run_now", shouldReschedule);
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
     * @param shouldPauseSchedule whether to disable the job
     * @return cancel result map
     */
    public Map<String, Object> cancelRun(String jobId, boolean shouldPauseSchedule) {
        synchronized (store) {
            HeartbeatJob job = store.getJob(jobId)
                    .orElseThrow(() -> HeartbeatException.notFound("job not found"));
            pauseOnCancel(job, shouldPauseSchedule);
            String runId = job.getRunState().getCurrentRunId();
            if (runId == null && job.isTerminal()) {
                return cancelResult(jobId, null, "idle", false, "job_terminal");
            }
            if (runId == null) {
                return cancelResult(jobId, null, "idle", shouldPauseSchedule, null);
            }
            cancelIntents.put(runId, shouldPauseSchedule);
            CancelOutcome outcome;
            try {
                outcome = cancelActiveRun(job, runId);
                if (!"failed".equals(outcome.cancelStatus())) {
                    onRunFinished(jobId, runId, "cancelled", null,
                            new RunFinishOptions(shouldPauseSchedule, false));
                }
            } finally {
                cancelIntents.remove(runId);
            }
            HeartbeatJob refreshed = store.getJob(jobId).orElse(job);
            refreshed.getRunState().setLastCancelStatus(outcome.cancelStatus());
            refreshed.getRunState().setLastCancelError(outcome.cancelError());
            refreshed.setUpdatedAt(nowSeconds());
            store.putJob(refreshed);
            return cancelResult(jobId, runId, outcome.cancelStatus(), shouldPauseSchedule, null);
        }
    }

    private void pauseOnCancel(HeartbeatJob job, boolean shouldPauseSchedule) {
        if (!shouldPauseSchedule) {
            return;
        }
        job.setEnabled(false);
        if (!job.isTerminal()) {
            job.setStatus(HeartbeatJob.STATUS_DISABLED);
            job.setNextRunAt(null);
        }
        job.setUpdatedAt(nowSeconds());
        store.putJob(job);
    }

    private CancelOutcome cancelActiveRun(HeartbeatJob job, String runId) {
        boolean isAccepted = executionClient.cancel(runId);
        if (isAccepted) {
            return new CancelOutcome("cancelled", null);
        }
        if (executionClient.isSessionBusy(job.getSessionId())) {
            return new CancelOutcome("failed",
                    "heartbeat execution still active after cancellation timeout");
        }
        return new CancelOutcome("not_found",
                "exact AgentServer heartbeat execution was not found");
    }

    private static Map<String, Object> cancelResult(String jobId, String cancelledRunId,
            String cancelStatus, boolean isPaused, String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("job_id", jobId);
        result.put("cancelled_run_id", cancelledRunId);
        result.put("cancel_status", cancelStatus);
        result.put("paused", isPaused);
        if (reason != null) {
            result.put("reason", reason);
        }
        return result;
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
     * @param options pause and queue processing options
     * @return true when the run matched
     */
    public boolean onRunFinished(String jobId, String runId, String outcome, String error,
            RunFinishOptions options) {
        Promotion promotion;
        boolean isMatched;
        synchronized (store) {
            HeartbeatJob job = store.getJob(jobId).orElse(null);
            if (job == null) {
                return false;
            }
            if (runId.equals(job.getRunState().getCurrentRunId())) {
                isMatched = true;
                boolean shouldPromote = completeActiveRun(job, runId, outcome, error, options);
                promotion = shouldPromote ? promoteQueuedRun(jobId) : null;
            } else {
                isMatched = false;
                promotion = isPromotableAfterMismatch(job, options)
                        ? promoteQueuedRun(jobId) : null;
            }
        }
        if (promotion != null && promotion.runId() != null) {
            startRun(promotion.job().getId(), promotion.runId(), nowSeconds(), "scheduler",
                    promotion.shouldReschedule());
        }
        return isMatched;
    }

    private boolean completeActiveRun(HeartbeatJob job, String runId, String outcome, String error,
            RunFinishOptions options) {
        String normalized = normalizeOutcome(outcome);
        Boolean isPauseIntent = cancelIntents.get(runId);
        boolean shouldPauseSchedule = options.shouldPauseSchedule();
        boolean shouldConsumeQueue = options.shouldConsumeQueue();
        if ("cancelled".equals(normalized) && isPauseIntent != null) {
            shouldPauseSchedule = isPauseIntent;
            shouldConsumeQueue = false;
        }
        boolean isCompletedAttempt = "succeeded".equals(normalized) || "failed".equals(normalized);
        int nextCount = job.getRunCount() + (isCompletedAttempt ? 1 : 0);
        boolean isTerminal = isCompletedAttempt
                && (HeartbeatSchedule.ONCE.equals(job.getSchedule().type())
                || (job.getMaxRuns() != null && nextCount >= job.getMaxRuns()));
        double now = nowSeconds();
        Double nextRunAt = resolveNextRunAfterRun(job, now);
        clearCurrentRun(job, normalized, error, nextCount, now);
        applyPostRunStatus(job, shouldPauseSchedule, isTerminal, nextRunAt, now);
        store.putJob(job);
        return shouldConsumeQueue && !job.isTerminal()
                && job.getRunState().getQueuedRunId() != null;
    }

    private Double resolveNextRunAfterRun(HeartbeatJob job, double now) {
        HeartbeatRunState state = job.getRunState();
        if (!"scheduler".equals(state.getCurrentTrigger()) && state.isCurrentReschedule()) {
            return computeNextRun(job, now);
        }
        return job.getNextRunAt();
    }

    private void clearCurrentRun(HeartbeatJob job, String normalized, String error,
            int nextCount, double now) {
        HeartbeatRunState state = job.getRunState();
        state.setLastRunStatus(normalized);
        state.setLastError(error);
        state.setCurrentRunId(null);
        state.setCurrentRunStartedAt(null);
        state.setCurrentTrigger(null);
        state.setCurrentReschedule(false);
        job.setRunCount(nextCount);
        job.setUpdatedAt(now);
    }

    private void applyPostRunStatus(HeartbeatJob job, boolean shouldPauseSchedule,
            boolean isTerminal, Double nextRunAt, double now) {
        if (shouldPauseSchedule || !job.isEnabled()) {
            markInactive(job, HeartbeatJob.STATUS_DISABLED);
        } else if (isTerminal) {
            markInactive(job, HeartbeatJob.STATUS_COMPLETED);
        } else {
            applyNextRun(job, nextRunAt, now);
        }
    }

    private void applyNextRun(HeartbeatJob job, Double nextRunAt, double now) {
        Double resolved = nextRunAt;
        if (resolved == null) {
            resolved = computeNextRun(job, now);
        }
        if (resolved == null) {
            markInactive(job, HeartbeatJob.STATUS_COMPLETED);
        } else {
            job.setStatus(HeartbeatJob.STATUS_SCHEDULED);
            job.setNextRunAt(resolved);
        }
    }

    private static void markInactive(HeartbeatJob job, String status) {
        job.setStatus(status);
        job.setEnabled(false);
        job.setNextRunAt(null);
    }

    private boolean isPromotableAfterMismatch(HeartbeatJob job, RunFinishOptions options) {
        return options.shouldConsumeQueue()
                && job.getRunState().getCurrentRunId() == null
                && job.getRunState().getQueuedRunId() != null
                && !job.isTerminal();
    }

    private Promotion promoteQueuedRun(String jobId) {
        Promotion result = null;
        HeartbeatJob candidate = store.getJob(jobId).orElse(null);
        if (candidate != null && !candidate.isTerminal() && candidate.isEnabled()
                && candidate.getRunState().getCurrentRunId() == null
                && candidate.getRunState().getQueuedRunId() != null) {
            String queuedRunId = candidate.getRunState().getQueuedRunId();
            boolean shouldReschedule = candidate.getRunState().isQueuedReschedule();
            candidate.getRunState().setQueuedRunId(null);
            candidate.getRunState().setQueuedTrigger(null);
            candidate.getRunState().setQueuedReschedule(false);
            store.putJob(candidate);
            result = new Promotion(candidate, queuedRunId, shouldReschedule);
        }
        return result;
    }

    private String startRun(String jobId, String runId, double now, String trigger,
            boolean shouldReschedule) {
        HeartbeatJob job;
        String decision;
        synchronized (store) {
            job = store.getJob(jobId).orElse(null);
            if (job == null) {
                return "missing";
            }
            String active = job.getRunState().getCurrentRunId();
            boolean isBusy = active != null || executionClient.isSessionBusy(job.getSessionId());
            if (isBusy) {
                decision = handleBusyConcurrency(job, runId, now, trigger, shouldReschedule);
                if (!"replace".equals(decision)) {
                    return decision;
                }
            } else {
                decision = "started";
            }
            markRunStarted(job, runId, now, trigger, shouldReschedule);
        }
        dispatchRun(job, runId, trigger, shouldReschedule);
        return decision;
    }

    private String handleBusyConcurrency(HeartbeatJob job, String runId, double now,
            String trigger, boolean shouldReschedule) {
        String policy = job.getConcurrencyPolicy();
        if ("queue".equals(policy)) {
            return queueRun(job, runId, now, trigger, shouldReschedule);
        }
        if ("replace".equals(policy)) {
            return replaceRun(job, job.getRunState().getCurrentRunId(), now);
        }
        skipScheduledRun(job, now, trigger);
        return "skip";
    }

    private String queueRun(HeartbeatJob job, String runId, double now, String trigger,
            boolean shouldReschedule) {
        if (job.getRunState().getQueuedRunId() != null) {
            return "coalesced";
        }
        job.getRunState().setQueuedRunId(runId);
        job.getRunState().setQueuedTrigger(trigger);
        job.getRunState().setQueuedReschedule(shouldReschedule);
        job.setUpdatedAt(now);
        store.putJob(job);
        return "queued";
    }

    private String replaceRun(HeartbeatJob job, String activeRunId, double now) {
        if (activeRunId == null) {
            return "previous_run_active";
        }
        if (!executionClient.cancel(activeRunId)) {
            return "cancel_failed";
        }
        job.getRunState().setCurrentRunId(null);
        job.getRunState().setCurrentRunStartedAt(null);
        job.setUpdatedAt(now);
        store.putJob(job);
        return "replace";
    }

    private void skipScheduledRun(HeartbeatJob job, double now, String trigger) {
        if (!"scheduler".equals(trigger)) {
            return;
        }
        job.getRunState().setSkippedCount(job.getRunState().getSkippedCount() + 1);
        job.getRunState().setLastRunStatus("skipped");
        Double next = computeNextRun(job, now);
        if (next == null) {
            markInactive(job, HeartbeatJob.STATUS_COMPLETED);
        } else {
            job.setNextRunAt(next);
        }
        job.setUpdatedAt(now);
        store.putJob(job);
    }

    private void markRunStarted(HeartbeatJob job, String runId, double now, String trigger,
            boolean shouldReschedule) {
        job.getRunState().setCurrentRunId(runId);
        job.getRunState().setCurrentRunStartedAt(now);
        job.getRunState().setCurrentTrigger(trigger);
        job.getRunState().setCurrentReschedule(shouldReschedule);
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
    }

    private void dispatchRun(HeartbeatJob job, String runId, String trigger,
            boolean shouldReschedule) {
        HeartbeatExecutionRequest request = new HeartbeatExecutionRequest(runId, job.getId(),
                job.getChannelId(), job.getSessionId(), job.getPrompt(), trigger, shouldReschedule,
                properties.getExecutionTimeoutSeconds());
        String finalJobId = job.getId();
        String finalRunId = runId;
        executionClient.dispatch(request, (finishedRunId, outcome, error) ->
                onRunFinished(finalJobId, finishedRunId, outcome, error,
                        new RunFinishOptions(false, true)));
    }

    private void tickSafely() {
        if (!isRunning) {
            return;
        }
        try {
            tickOnce();
        } catch (HeartbeatException | IllegalStateException exception) {
            LOG.error("heartbeat tick failed", exception);
        }
    }

    private String newRunId(HeartbeatJob job, double now) {
        return "hb_run_" + job.getId() + "_" + epochMillis(now);
    }

    private static long epochMillis(double epochSeconds) {
        return BigDecimal.valueOf(epochSeconds).movePointRight(3).longValue();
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
            iso = ZonedDateTime.ofInstant(Instant.ofEpochMilli(epochMillis(ts)), ZoneId.of(timezone))
                    .format(OFFSET_FORMAT);
        } catch (java.time.DateTimeException exception) {
            LOG.debug("heartbeat preview timezone invalid tz={}", timezone, exception);
        }
        item.put("iso", iso);
        return item;
    }

    private static Map<String, Object> runNowResult(boolean isAccepted, String runId, String sessionId,
            String reason) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", isAccepted);
        result.put("run_id", runId);
        result.put("session_id", sessionId);
        if (reason != null) {
            result.put("reason", reason);
        }
        return result;
    }

    /**
     * Options controlling how a finished heartbeat run is handled.
     *
     * @param shouldPauseSchedule whether to pause scheduling after the run
     * @param shouldConsumeQueue whether to promote a queued run when possible
     * @since 0.1.6
     */
    public record RunFinishOptions(boolean shouldPauseSchedule, boolean shouldConsumeQueue) {
    }

    /**
     * Result of attempting to cancel an active run.
     *
     * @param cancelStatus cancellation status text
     * @param cancelError optional cancellation error text
     */
    private record CancelOutcome(String cancelStatus, String cancelError) {
    }

    /**
     * Queued run selected for promotion.
     *
     * @param job candidate job
     * @param runId queued run id
     * @param shouldReschedule whether the promoted run should reschedule
     */
    private record Promotion(HeartbeatJob job, String runId, boolean shouldReschedule) {
    }
}
