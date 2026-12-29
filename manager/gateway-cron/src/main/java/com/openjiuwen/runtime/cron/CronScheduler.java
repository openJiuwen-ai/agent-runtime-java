/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.runtime.cron;

import com.openjiuwen.runtime.scheduler.cron.CronExpressionException;
import com.openjiuwen.runtime.scheduler.cron.StandardCronExpression;

import redis.clients.jedis.exceptions.JedisException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Enterprise cron scheduler: in-memory wake heap, fixed tick, conditional DB
 * claim and bounded execution pool.
 *
 * <p>Every replica keeps its own heap. When a wake is due, the replica runs
 * the same conditional UPDATE as Python ({@code next_run_at = :fire_at} and
 * {@code enabled = true AND expired = false}). Only the replica whose update
 * reports one row executes and pushes; the others skip.</p>
 *
 * @since 0.1.5
 */
public class CronScheduler implements SmartLifecycle {
    private static final Logger LOG = LoggerFactory.getLogger(CronScheduler.class);
    private static final int INITIAL_HEAP_CAPACITY = 64;
    private static final long SHUTDOWN_AWAIT_SECONDS = 10L;
    private static final long ACTIVE_SESSION_DEFAULT_TTL_SECONDS = 3600L;

    private final CronJobRepository repository;
    private final CronExecutionClient executionClient;
    private final CronPushDispatcher pushDispatcher;
    private final CronLiveHub liveHub;
    private final GatewayCronProperties properties;
    private final Clock clock;
    private final CronRedisSupport redisSupport;
    private final String redisKeyPrefix;
    private final ConcurrentHashMap<String, CronRunState> runs = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, CronExecutionRequest> runRequests = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PermissionHold> permissionHolds = new ConcurrentHashMap<>();
    private final Object heapLock = new Object();
    private final PriorityQueue<WakeEvent> heap =
            new PriorityQueue<>(Comparator.comparing(WakeEvent::wakeAt));
    private final Map<String, ScheduledJob> scheduled = new ConcurrentHashMap<>();

    private ScheduledThreadPoolExecutor tickExecutor;
    private ThreadPoolExecutor executionExecutor;
    private volatile boolean isRunning;
    private volatile Instant startedAt;
    private volatile long lastReloadMillis;

    /**
     * Creates the scheduler.
     *
     * @param repository cron job repository
     * @param executionClient AgentServer execution adapter
     * @param pushDispatcher result push adapter
     * @param liveHub live SSE hub
     * @param properties scheduler settings
     * @param clock clock used for all scheduling decisions
     */
    public CronScheduler(CronJobRepository repository, CronExecutionClient executionClient,
            CronPushDispatcher pushDispatcher, CronLiveHub liveHub, GatewayCronProperties properties, Clock clock) {
        this(repository, executionClient, pushDispatcher, liveHub, properties, clock, null, "");
    }

    /**
     * Creates the scheduler with optional Redis permission hold support.
     *
     * @param repository cron job repository
     * @param executionClient AgentServer execution adapter
     * @param pushDispatcher result push adapter
     * @param liveHub live SSE hub
     * @param properties scheduler settings
     * @param clock clock used for all scheduling decisions
     * @param redisSupport optional Redis support, null for local-only mode
     * @param redisKeyPrefix Redis key prefix matching Python Gateway
     */
    public CronScheduler(CronJobRepository repository, CronExecutionClient executionClient,
            CronPushDispatcher pushDispatcher, CronLiveHub liveHub, GatewayCronProperties properties,
            Clock clock, CronRedisSupport redisSupport, String redisKeyPrefix) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.executionClient = Objects.requireNonNull(executionClient, "executionClient");
        this.pushDispatcher = Objects.requireNonNull(pushDispatcher, "pushDispatcher");
        this.liveHub = Objects.requireNonNull(liveHub, "liveHub");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.redisSupport = redisSupport;
        this.redisKeyPrefix = normalizeRedisPrefix(redisKeyPrefix);
    }

    @Override
    public void start() {
        if (isRunning) {
            return;
        }
        isRunning = true;
        startedAt = clock.instant();
        lastReloadMillis = 0L;
        int threads = Math.max(1, properties.getExecutionThreads());
        int queueCapacity = Math.max(1, properties.getExecutionQueueCapacity());
        executionExecutor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(queueCapacity), threadFactory("cron-exec-"),
                new ThreadPoolExecutor.AbortPolicy());
        tickExecutor = new ScheduledThreadPoolExecutor(1, threadFactory("cron-tick-"));
        tickExecutor.setRemoveOnCancelPolicy(true);
        tickExecutor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        reload();
        tickExecutor.scheduleWithFixedDelay(this::tickSafely, properties.getTickMs(),
                Math.max(50L, properties.getTickMs()), TimeUnit.MILLISECONDS);
        LOG.info("cron scheduler started tickMs={} reloadMs={} graceSeconds={}",
                properties.getTickMs(), properties.getReloadMs(), properties.getStartupGraceSeconds());
    }

    @Override
    public void stop() {
        isRunning = false;
        if (tickExecutor != null) {
            tickExecutor.shutdownNow();
        }
        if (executionExecutor != null) {
            executionExecutor.shutdown();
            try {
                if (!executionExecutor.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                    executionExecutor.shutdownNow();
                }
            } catch (InterruptedException exception) {
                LOG.debug("cron scheduler shutdown interrupted", exception);
                executionExecutor.shutdownNow();
            }
        }
        synchronized (heapLock) {
            heap.clear();
            scheduled.clear();
        }
    }

    @Override
    public boolean isRunning() {
        return isRunning;
    }

    /**
     * Reloads active jobs from the repository and rebuilds the wake heap.
     */
    public void reload() {
        List<CronJob> activeJobs;
        try {
            activeJobs = repository.listActive();
        } catch (CronPersistenceException exception) {
            LOG.error("cron reload failed; keeping previous heap", exception);
            return;
        }
        Instant now = clock.instant();
        Map<String, ScheduledJob> nextScheduled = new ConcurrentHashMap<>();
        List<WakeEvent> events = new ArrayList<>();
        long graceSeconds = Math.max(0L, properties.getStartupGraceSeconds());
        Instant graceEnd = startedAt == null ? now : startedAt.plusSeconds(graceSeconds);
        for (CronJob job : activeJobs) {
            if (!job.isEnabled() || job.isExpired() || job.getNextRunAt() == null) {
                continue;
            }
            Instant wakeAt = job.getNextRunAt().minusSeconds(Math.max(0, job.getWakeOffsetSeconds()));
            if (startedAt != null && wakeAt.isBefore(startedAt) && now.isBefore(graceEnd)) {
                LOG.info("skip stale wake during startup grace jobId={} wakeAt={}", job.getId(), wakeAt);
                continue;
            }
            nextScheduled.put(job.getId(), new ScheduledJob(job, wakeAt));
            events.add(new WakeEvent(job.getId(), job, job.getNextRunAt(), wakeAt));
        }
        synchronized (heapLock) {
            scheduled.clear();
            scheduled.putAll(nextScheduled);
            heap.clear();
            heap.addAll(events);
        }
        lastReloadMillis = now.toEpochMilli();
    }

    /**
     * Processes due wakes once. Exposed for deterministic tests.
     *
     * @return number of due wakes processed
     */
    public int tickOnce() {
        if (!properties.isClaimEnabled()) {
            return 0;
        }
        Instant now = clock.instant();
        if (lastReloadMillis == 0L
                || now.toEpochMilli() - lastReloadMillis >= Math.max(1L, properties.getReloadMs())) {
            reload();
        }
        List<WakeEvent> due = new ArrayList<>();
        synchronized (heapLock) {
            while (!heap.isEmpty() && !heap.peek().wakeAt().isAfter(now)) {
                WakeEvent event = heap.poll();
                ScheduledJob current = scheduled.get(event.jobId());
                if (current == null || !current.wakeAt().equals(event.wakeAt())) {
                    continue;
                }
                scheduled.remove(event.jobId());
                due.add(event);
            }
        }
        int processed = 0;
        for (WakeEvent event : due) {
            handleWake(event, now);
            processed++;
        }
        return processed;
    }

    /**
     * Triggers an immediate run, bypassing DB claim as Python run_now does.
     *
     * @param job job to run
     * @return accepted run information
     */
    public RunNowResult triggerRunNow(CronJob job) {
        Instant now = clock.instant();
        PermissionHoldLookup lookup = lookupPermissionHold(job.getId());
        if (lookup.isUnavailable()) {
            throw new CronApiException("SERVICE_UNAVAILABLE",
                    "cron permission hold state unavailable; refusing new run (fail-closed)",
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        }
        PermissionHold hold = lookup.hold();
        if (hold != null) {
            return new RunNowResult(hold.runId(), hold.sessionId(), true, true);
        }
        String runId = job.getId() + ":" + now.getEpochSecond();
        CronRunState state = new CronRunState(runId, job.getId(), now, now, true, true);
        CronRunState existing = runs.putIfAbsent(runId, state);
        if (existing != null) {
            return new RunNowResult(existing.getRunId(), existing.getSessionId(),
                    existing.getPhase() == CronRunState.Phase.AWAITING_APPROVAL, false);
        }
        CronExecutionRequest request = buildRequest(job, runId, now, now, true);
        runRequests.put(runId, request);
        CronExecutionSession session;
        try {
            session = executionClient.openSession(request);
        } catch (CronExecutionException exception) {
            runs.remove(runId, state);
            runRequests.remove(runId);
            LOG.error("cron openSession failed runId={} jobId={}", runId, job.getId(), exception);
            throw CronApiException.internalError("failed to open cron execution session");
        }
        state.setSessionId(session.sessionId());
        state.setPhase(session.isAwaitingApproval()
                ? CronRunState.Phase.AWAITING_APPROVAL : CronRunState.Phase.RUNNING);
        publishActiveSession(job.getId(), session.sessionId(), request.timeoutSeconds());
        publishLive(job, state);
        submitRunTask(job, state, request, session);
        return new RunNowResult(runId, session.sessionId(), session.isAwaitingApproval(),
                session.isReusedPendingSession());
    }

    /**
     * Returns the active execution session id for a job, if any.
     *
     * @param jobId job id
     * @return active session id or null
     */
    public String activeSessionId(String jobId) {
        String result = null;
        for (CronRunState state : runs.values()) {
            if (state.getJobId().equals(jobId) && state.isActive() && state.getSessionId() != null) {
                return state.getSessionId();
            }
        }
        if (redisSupport == null || !properties.isEnterprise() || jobId == null || jobId.isBlank()) {
            return result;
        }
        try {
            String value = redisSupport.get(activeSessionKey(jobId));
            if (value != null && !value.isBlank()) {
                result = value.trim();
            }
        } catch (JedisException exception) {
            LOG.warn("cron active session redis read failed jobId={}", jobId, exception);
        }
        return result;
    }

    /**
     * Deletes the persisted execution sessions of a job on the AgentServer
     * (Python {@code cron.sessions.delete}).
     *
     * @param jobId cron job id
     * @param tenant tenant that owns the job
     */
    public void deleteCronSessions(String jobId, CronTenantIdentity tenant) {
        try {
            executionClient.deleteCronSessions(jobId, tenant);
        } catch (CronExecutionException exception) {
            org.springframework.http.HttpStatus status = "SESSION_BUSY".equals(exception.getCode())
                    ? org.springframework.http.HttpStatus.CONFLICT
                    : "NOT_FOUND".equals(exception.getCode())
                            ? org.springframework.http.HttpStatus.NOT_FOUND
                            : org.springframework.http.HttpStatus.INTERNAL_SERVER_ERROR;
            throw new CronApiException(exception.getCode(), exception.getMessage(), status);
        }
    }

    /**
     * Returns an in-memory run state by id (diagnostics and tests).
     *
     * @param runId run id
     * @return state when present
     */
    public Optional<CronRunState> findRun(String runId) {
        return Optional.ofNullable(runs.get(runId));
    }

    /**
     * Cancels all active runs of a deleted job, mirroring Python
     * {@code stop_job_runs}.
     *
     * @param jobId cron job id
     */
    public void cancelRunsForJob(String jobId) {
        clearAllPermissionHold(jobId);
        clearActiveSession(jobId);
        List<CronRunState> matching = new ArrayList<>();
        for (CronRunState state : runs.values()) {
            if (jobId.equals(state.getJobId()) && state.isActive()) {
                matching.add(state);
            }
        }
        for (CronRunState state : matching) {
            CronExecutionRequest request = runRequests.get(state.getRunId());
            if (request != null && state.getSessionId() != null) {
                try {
                    executionClient.cancel(
                            new CronExecutionSession(state.getSessionId(),
                                    state.getPhase() == CronRunState.Phase.AWAITING_APPROVAL, false),
                            request, "cron_delete");
                } catch (CronExecutionException exception) {
                    LOG.warn("cron cancel failed runId={}", state.getRunId(), exception);
                }
            }
            state.setPhase(CronRunState.Phase.FAILED);
            runRequests.remove(state.getRunId());
        }
    }

    /**
     * Clears an approval hold when a user resumes/approves a session.
     *
     * @param sessionId execution session id
     */
    public void markPermissionResumed(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        String target = sessionId.trim();
        List<String> releasedJobs = new ArrayList<>();
        for (Map.Entry<String, PermissionHold> entry : permissionHolds.entrySet()) {
            if (target.equals(entry.getValue().sessionId())) {
                permissionHolds.remove(entry.getKey(), entry.getValue());
                releasedJobs.add(entry.getKey());
            }
        }
        if (redisSupport != null) {
            try {
                String jobId = redisSupport.get(holdBySessionKey(target));
                if (jobId != null && !jobId.isBlank()) {
                    redisSupport.delete(holdKey(jobId.trim()));
                    releasedJobs.add(jobId.trim());
                }
                redisSupport.delete(holdBySessionKey(target));
            } catch (JedisException exception) {
                LOG.warn("cron permission hold redis clear failed sessionId={}", target, exception);
            }
        }
        for (CronRunState state : runs.values()) {
            if (target.equals(state.getSessionId())
                    && state.getPhase() == CronRunState.Phase.AWAITING_APPROVAL) {
                state.setPhase(CronRunState.Phase.COMPLETED);
                runRequests.remove(state.getRunId());
                if (!releasedJobs.contains(state.getJobId())) {
                    releasedJobs.add(state.getJobId());
                }
            }
        }
        for (String jobId : releasedJobs) {
            clearActiveSession(jobId);
        }
        if (!releasedJobs.isEmpty()) {
            LOG.info("cron permission hold released sessionId={} jobs={}", target, releasedJobs);
        }
    }

    private PermissionHoldLookup lookupPermissionHold(String jobId) {
        PermissionHold local = activeLocalPermissionHold(jobId);
        if (redisSupport == null) {
            return new PermissionHoldLookup(local, false);
        }
        try {
            String raw = redisSupport.get(holdKey(jobId));
            String heldSession = raw == null ? "" : raw.trim();
            if (heldSession.isEmpty()) {
                if (local != null) {
                    permissionHolds.remove(jobId, local);
                }
                return new PermissionHoldLookup(null, false);
            }
            if (local != null && heldSession.equals(local.sessionId())) {
                return new PermissionHoldLookup(local, false);
            }
            return new PermissionHoldLookup(
                    new PermissionHold(heldSession, findRunIdBySession(heldSession), null), false);
        } catch (JedisException exception) {
            LOG.warn("cron permission hold redis read failed jobId={}", jobId, exception);
            return new PermissionHoldLookup(null, true);
        }
    }

    private PermissionHold activeLocalPermissionHold(String jobId) {
        PermissionHold hold = permissionHolds.get(jobId);
        PermissionHold result = null;
        if (hold != null) {
            if (hold.expiresAt() != null && !clock.instant().isBefore(hold.expiresAt())) {
                permissionHolds.remove(jobId, hold);
            } else {
                result = hold;
            }
        }
        return result;
    }

    private String findRunIdBySession(String sessionId) {
        for (CronRunState state : runs.values()) {
            if (sessionId.equals(state.getSessionId())
                    && state.getPhase() == CronRunState.Phase.AWAITING_APPROVAL) {
                return state.getRunId();
            }
        }
        for (CronRunState state : runs.values()) {
            if (sessionId.equals(state.getSessionId()) && state.isActive()) {
                return state.getRunId();
            }
        }
        return "";
    }

    private void writePermissionHold(String jobId, String sessionId, int timeoutSeconds) {
        long ttl = Math.max(60L, timeoutSeconds);
        permissionHolds.put(jobId, new PermissionHold(sessionId, currentRunIdFor(jobId, sessionId),
                clock.instant().plusSeconds(ttl)));
        if (redisSupport == null) {
            return;
        }
        try {
            redisSupport.setex(holdKey(jobId), ttl, sessionId);
            if (sessionId != null && !sessionId.isBlank()) {
                redisSupport.setex(holdBySessionKey(sessionId), ttl, jobId);
            }
        } catch (JedisException exception) {
            LOG.warn("cron permission hold redis write failed jobId={}", jobId, exception);
        }
    }

    private String currentRunIdFor(String jobId, String sessionId) {
        for (CronRunState state : runs.values()) {
            if (jobId.equals(state.getJobId()) && sessionIdEquals(state, sessionId)) {
                return state.getRunId();
            }
        }
        return "";
    }

    private static boolean sessionIdEquals(CronRunState state, String sessionId) {
        return sessionId != null && sessionId.equals(state.getSessionId());
    }

    private void clearFinishedPermissionHold(String jobId, String sessionId) {
        PermissionHold current = permissionHolds.get(jobId);
        boolean isLocalMatched = current != null && sessionId != null
                && sessionId.equals(current.sessionId());
        if (isLocalMatched) {
            permissionHolds.remove(jobId, current);
        }
        if (redisSupport == null || (!isLocalMatched && current != null)) {
            return;
        }
        try {
            String raw = redisSupport.get(holdKey(jobId));
            if (raw != null && sessionId != null && raw.trim().equals(sessionId)) {
                redisSupport.delete(holdKey(jobId));
                redisSupport.delete(holdBySessionKey(sessionId));
                permissionHolds.remove(jobId);
            }
        } catch (JedisException exception) {
            LOG.warn("cron permission hold redis clear failed jobId={}", jobId, exception);
        }
    }

    private void clearAllPermissionHold(String jobId) {
        PermissionHold local = permissionHolds.remove(jobId);
        if (redisSupport == null) {
            return;
        }
        try {
            String raw = redisSupport.get(holdKey(jobId));
            if (raw != null && !raw.isBlank()) {
                redisSupport.delete(holdBySessionKey(raw.trim()));
            }
            if (local != null && local.sessionId() != null && !local.sessionId().isBlank()) {
                redisSupport.delete(holdBySessionKey(local.sessionId()));
            }
            redisSupport.delete(holdKey(jobId));
        } catch (JedisException exception) {
            LOG.warn("cron permission hold redis clear failed jobId={}", jobId, exception);
        }
    }

    private void publishActiveSession(String jobId, String sessionId, int timeoutSeconds) {
        if (redisSupport == null || !properties.isEnterprise() || sessionId == null || sessionId.isBlank()) {
            return;
        }
        long ttl = Math.max(60L, timeoutSeconds > 0 ? (long) timeoutSeconds : ACTIVE_SESSION_DEFAULT_TTL_SECONDS);
        try {
            redisSupport.setex(activeSessionKey(jobId), ttl, sessionId);
        } catch (JedisException exception) {
            LOG.warn("cron active session redis write failed jobId={}", jobId, exception);
        }
    }

    private void clearActiveSession(String jobId) {
        if (redisSupport == null || !properties.isEnterprise() || jobId == null || jobId.isBlank()) {
            return;
        }
        try {
            redisSupport.delete(activeSessionKey(jobId));
        } catch (JedisException exception) {
            LOG.warn("cron active session redis clear failed jobId={}", jobId, exception);
        }
    }

    private String activeSessionKey(String jobId) {
        return redisKeyPrefix + "gateway:cron_active_session:" + jobId;
    }

    private String holdKey(String jobId) {
        return redisKeyPrefix + "gateway:cron_permission_hold:" + jobId;
    }

    private String holdBySessionKey(String sessionId) {
        return redisKeyPrefix + "gateway:cron_permission_hold_by_session:" + sessionId;
    }

    private static String normalizeRedisPrefix(String prefix) {
        String value = prefix == null ? "" : prefix.trim();
        if (value.isEmpty()) {
            return "";
        }
        return value.endsWith(":") ? value : value + ":";
    }

    private record PermissionHold(String sessionId, String runId, Instant expiresAt) {
    }

    private record PermissionHoldLookup(PermissionHold hold, boolean isUnavailable) {
    }

    private void tickSafely() {
        if (!isRunning) {
            return;
        }
        try {
            tickOnce();
        } catch (CronPersistenceException exception) {
            LOG.error("cron tick persistence failure", exception);
        }
    }

    private void handleWake(WakeEvent event, Instant now) {
        CronJob job = event.job();
        if (job == null) {
            return;
        }
        Optional<StandardCronExpression> expression = parseJobCron(job);
        if (expression.isEmpty()) {
            return;
        }
        Instant fireAt = event.fireAt();
        if (!claimWake(job, fireAt, now, expression.get())) {
            return;
        }
        PermissionHoldLookup holdLookup = lookupPermissionHold(job.getId());
        if (holdLookup.isUnavailable() || holdLookup.hold() != null) {
            LOG.info("cron wake skipped permission hold jobId={} fireAt={} unavailable={}",
                    job.getId(), fireAt, holdLookup.isUnavailable());
            return;
        }
        String runId = job.getId() + ":" + fireAt.getEpochSecond();
        CronRunState state = new CronRunState(runId, job.getId(), fireAt, fireAt, true);
        if (runs.putIfAbsent(runId, state) != null) {
            LOG.info("cron run already registered jobId={} runId={}", job.getId(), runId);
            return;
        }
        CronExecutionRequest request = buildRequest(job, runId, fireAt, fireAt, false);
        runRequests.put(runId, request);
        submitScheduled(job, state, request);
    }

    private static Optional<StandardCronExpression> parseJobCron(CronJob job) {
        Optional<StandardCronExpression> result = Optional.empty();
        try {
            result = Optional.of(StandardCronExpression.parse(job.getCronExpr()));
        } catch (CronExpressionException exception) {
            LOG.error("cron job has invalid expression jobId={} expr={}", job.getId(),
                    job.getCronExpr(), exception);
        }
        return result;
    }

    private boolean claimWake(CronJob job, Instant fireAt, Instant now, StandardCronExpression expression) {
        ZoneId zone = resolveZone(job.getTimezone());
        boolean isOneshot = job.isDeleteAfterRun();
        Optional<Instant> nextRun = Optional.empty();
        if (!isOneshot) {
            Instant base = fireAt.isAfter(now) ? fireAt : now;
            nextRun = expression.nextFireTimeWithinHorizon(base, zone);
            if (nextRun.isEmpty()) {
                isOneshot = true;
            }
        }
        boolean isClaimed;
        if (isOneshot) {
            isClaimed = repository.claimOneshot(job.getId(), fireAt, now);
        } else {
            isClaimed = repository.claimPeriodic(job.getId(), fireAt, nextRun.get(), now);
        }
        if (!isClaimed) {
            LOG.info("cron claim lost jobId={} fireAt={}", job.getId(), fireAt);
        }
        return isClaimed;
    }

    private void submitScheduled(CronJob job, CronRunState state, CronExecutionRequest request) {
        try {
            executionExecutor.execute(() -> executeScheduled(job, state, request));
        } catch (RejectedExecutionException exception) {
            state.setPhase(CronRunState.Phase.FAILED);
            LOG.error("cron execution queue rejected runId={}", state.getRunId(), exception);
        }
    }

    private void executeScheduled(CronJob job, CronRunState state, CronExecutionRequest request) {
        try {
            CronExecutionSession session = executionClient.openSession(request);
            state.setSessionId(session.sessionId());
            state.setPhase(session.isAwaitingApproval()
                    ? CronRunState.Phase.AWAITING_APPROVAL : CronRunState.Phase.RUNNING);
            publishActiveSession(job.getId(), session.sessionId(), request.timeoutSeconds());
            publishLive(job, state);
            finishRun(job, state, request, session);
        } catch (CronExecutionException exception) {
            LOG.error("cron session open failed runId={} jobId={}", state.getRunId(), job.getId(), exception);
            clearActiveSession(job.getId());
            runRequests.remove(state.getRunId());
            state.setPhase(CronRunState.Phase.FAILED);
            dispatchPush(job, state, null, false, true);
            publishLive(job, state);
        }
    }

    private void submitRunTask(CronJob job, CronRunState state, CronExecutionRequest request,
            CronExecutionSession session) {
        try {
            executionExecutor.execute(() -> {
                try {
                    finishRun(job, state, request, session);
                } catch (CronExecutionException exception) {
                    LOG.error("cron run failed runId={} jobId={}", state.getRunId(), job.getId(), exception);
                    clearActiveSession(job.getId());
                    state.setPhase(CronRunState.Phase.FAILED);
                    dispatchPush(job, state, null, false, true);
                    publishLive(job, state);
                }
            });
        } catch (RejectedExecutionException exception) {
            state.setPhase(CronRunState.Phase.FAILED);
            LOG.error("cron execution queue rejected runId={}", state.getRunId(), exception);
            throw new CronApiException("SERVICE_UNAVAILABLE", "cron execution queue is full",
                    org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE);
        }
    }

    private void finishRun(CronJob job, CronRunState state, CronExecutionRequest request,
            CronExecutionSession session) {
        if (session.isAwaitingApproval()) {
            state.setPhase(CronRunState.Phase.AWAITING_APPROVAL);
            persistLastSession(job, session.sessionId());
            dispatchPush(job, state, null, true, false);
            publishLive(job, state);
            return;
        }
        CronExecutionResult result = executionClient.run(session, request);
        state.setFinalText(result.finalText());
        state.setResultStatus(result.status());
        if (result.isAwaitingApproval()) {
            state.setPhase(CronRunState.Phase.AWAITING_APPROVAL);
            persistLastSession(job, session.sessionId());
            writePermissionHold(job.getId(), session.sessionId(), request.timeoutSeconds());
            publishLive(job, state);
            return;
        }
        clearFinishedPermissionHold(job.getId(), session.sessionId());
        clearActiveSession(job.getId());
        runRequests.remove(request.runId());
        state.setPhase(result.isFailed() ? CronRunState.Phase.FAILED : CronRunState.Phase.COMPLETED);
        persistLastSession(job, session.sessionId());
        boolean isProactiveTick = "proactive.tick".equals(job.getMode());
        boolean isProactiveNotice = state.isManuallyTriggered()
                && (result.isFailed() || "skipped".equals(result.status()));
        if (!isProactiveTick || isProactiveNotice) {
            dispatchPush(job, state, result.finalText(), false, result.isFailed());
        }
        publishLive(job, state);
    }

    private void persistLastSession(CronJob job, String sessionId) {
        try {
            repository.updateLastSessionId(job.getId(), sessionId, clock.instant());
        } catch (CronPersistenceException exception) {
            LOG.warn("failed to persist last_session_id jobId={}", job.getId(), exception);
        }
    }

    private void dispatchPush(CronJob job, CronRunState state, String finalText, boolean isPlaceholder,
            boolean isFailed) {
        if (!state.isClaimedByThisReplica()) {
            return;
        }
        CronPushMessage message = new CronPushMessage(state.getRunId(), job.getId(), job.getName(),
                new CronTenantIdentity(job.getGroupId(), job.getBotId(), job.getUserId()), job.getTargets(),
                finalText, isPlaceholder, isFailed, state.getPushAt(), state.getSessionId(),
                job.getSessionId(), job.getChatType(), job.dataString(CronJob.DATA_APP_ID), state.getFireAt(),
                job.getTimezone(), job.getMode(), state.isManuallyTriggered(),
                state.getResultStatus());
        try {
            pushDispatcher.dispatch(message);
        } catch (IllegalStateException exception) {
            LOG.warn("cron push dispatch failed runId={}", state.getRunId(), exception);
        }
    }

    private void publishLive(CronJob job, CronRunState state) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", state.getRunId());
        payload.put("job_id", state.getJobId());
        payload.put("job_name", job.getName());
        payload.put("session_id", state.getSessionId());
        payload.put("status", state.getPhase().name().toLowerCase());
        payload.put("group_id", job.getGroupId());
        payload.put("bot_id", job.getBotId());
        payload.put("user_id", job.getUserId());
        payload.put("targets", job.getTargets());
        liveHub.publish(scopeKey(job.getGroupId(), job.getBotId(), job.getUserId()), payload);
    }

    private static String scopeKey(String groupId, String botId, String userId) {
        return groupId + "|" + botId + "|" + userId;
    }

    private CronExecutionRequest buildRequest(CronJob job, String runId, Instant fireAt, Instant pushAt,
            boolean isManual) {
        Map<String, Object> selection = null;
        Object rawSelection = job.getData().get(CronJob.DATA_MODEL_SELECTION);
        if (rawSelection instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) map;
            selection = typed;
        }
        int timeout = Optional.ofNullable(job.dataInteger(CronJob.DATA_TIMEOUT_SECONDS)).orElse(3600);
        return new CronExecutionRequest(runId, job.getId(),
                new CronTenantIdentity(job.getGroupId(), job.getBotId(), job.getUserId()), job.getName(),
                job.getDescription(), job.getMode(), job.projectId(), job.workMode(),
                job.dataString(CronJob.DATA_MODEL_NAME), selection, job.dataStringList(CronJob.DATA_MCP),
                job.getTargets(), timeout, fireAt, pushAt, isManual,
                job.dataString(CronJob.DATA_APP_ID), job.getTimezone(),
                job.dataString(CronJob.DATA_CREDENTIAL_REF));
    }

    private static ZoneId resolveZone(String timezone) {
        if (timezone == null || timezone.isBlank()) {
            return ZoneId.of("Asia/Shanghai");
        }
        try {
            return ZoneId.of(timezone);
        } catch (java.time.DateTimeException exception) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static ThreadFactory threadFactory(String prefix) {
        AtomicInteger counter = new AtomicInteger();
        return runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName(prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) ->
                    LOG.error("cron thread failed thread={}", source.getName(), error));
            return thread;
        };
    }

    /**
     * Result of {@link #triggerRunNow(CronJob)}.
     *
     * @param runId run id
     * @param sessionId execution session id
     * @param isAwaitingApproval whether execution is paused for approval
     * @param isReusedPendingSession whether a pending session was reused
     * @since 0.1.5
     */
    public record RunNowResult(String runId, String sessionId, boolean isAwaitingApproval,
            boolean isReusedPendingSession) {
        /**
         * Returns whether execution is paused for approval.
         *
         * @return true when paused for approval
         */
        public boolean awaitingApproval() {
            return isAwaitingApproval;
        }

        /**
         * Returns whether a pending session was reused.
         *
         * @return true when a pending session was reused
         */
        public boolean reusedPendingSession() {
            return isReusedPendingSession;
        }
    }

    private record WakeEvent(String jobId, CronJob job, Instant fireAt, Instant wakeAt) {
    }

    private record ScheduledJob(CronJob job, Instant wakeAt) {
    }
}
