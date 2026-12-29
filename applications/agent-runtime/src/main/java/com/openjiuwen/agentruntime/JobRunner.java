/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import com.openjiuwen.runtime.service.context.RedisCompat;

/**
 * Port of agent_runtime/main.py.
 *
 * <p>Single-leader periodic job returned by {@link OrchestratorSystemContext#createSingleLeaderJob}: the job
 * runner that {@code SystemContext.create_single_leader_job} assembles in Python. It is a condensed port of the
 * service framework pieces main.py relies on ({@code service/context/periodic/factory.py}, {@code runner.py},
 * {@code lock.py}, {@code clock.py}, {@code schedule/interval.py} and {@code coordinator/single_leader.py}),
 * which no other unit ports:
 * <ol>
 * <li>Clock: Redis {@code TIME} once per round, local monotonic time in between
 * ({@code RedisAlignedClock}).</li>
 * <li>Schedule: fire at the next wall-clock multiple of the interval ({@code IntervalSchedule}).</li>
 * <li>Coordination per tick: wake up {@code gather_window} early, enroll in {@code <stem>:candidates:<epoch>}
 * (SADD + EXPIRE in one script), sleep until the fire time, enroll again, draw the winner
 * ({@code <stem>:winner:<epoch>}, SRANDMEMBER + SET NX); only the winner takes the execution lock
 * ({@code SET lock_key token NX EX ttl}) and renews it in the background ({@code TickLock}).</li>
 * <li>The tick runs with an optional timeout; losing the lock aborts the running tick; the lock is released
 * by owner token at the end of every tick.</li>
 * </ol>
 * Lua scripts are the verbatim Python scripts in {@code lua/periodic/}; when the server refuses EVAL the
 * WATCH/MULTI/EXEC equivalents are used through {@link RedisCompat#evalOrWatch}.
 *
 * <p>Lock token format: {@code "{name}:{instance_id}:{uuid4}"} (read back by
 * {@link OrchestratorSystemContext#jobsSnapshot()} to report the current leader).
 *
 * @since 2026-12-18
 */
public final class JobRunner {
    /** Lower bound of the execution lock lease (seconds), see the Python factory comment. */
    public static final int LOCK_TTL_FLOOR_SEC = 10;

    /** Lower bound of the candidates/winner metadata TTL (seconds). */
    public static final int META_TTL_FLOOR_SEC = 3;

    /** Default gather window (seconds) before each fire time. */
    public static final double DEFAULT_GATHER_WINDOW_SEC = 0.08;

    private static final Logger LOG = LoggerFactory.getLogger(JobRunner.class);

    private static final double STOP_TIMEOUT_SEC = 3.0;

    private static final double TIME_FAIL_SLEEP_SEC = 0.5;

    private static final long TICK_HEARTBEAT_EVERY = 600;

    private static final double TICK_SLOW_MS = 1000.0;

    private static final double MAX_HOLD_SLACK_SEC = 5.0;

    private static final int MAX_TICK_THREADS = 4;

    private static final int ELECT_WATCH_ATTEMPTS = 3;

    /** Non-empty closed hash tag: at least one non-brace character between the braces. */
    private static final Pattern META_TAG_RE = Pattern.compile("\\{[^{}]+\\}");

    private static final DefaultRedisScript<String> ELECT_LUA = script("elect.lua", String.class);

    private static final DefaultRedisScript<Long> ENROLL_LUA = script("enroll.lua", Long.class);

    private static final DefaultRedisScript<Long> RELEASE_IF_OWNER_LUA = script("release_if_owner.lua", Long.class);

    private static final DefaultRedisScript<Long> RENEW_IF_OWNER_LUA = script("renew_if_owner.lua", Long.class);

    private final String name;

    private final StringRedisTemplate redis;

    private final String instanceId;

    private final Runnable onTick;

    private final int intervalSec;

    private final double gatherWindowSec;

    private final String lockKey;

    private final int lockTtlSec;

    private final int metaTtlSec;

    private final Double tickTimeoutSec;

    private final Double maxHoldSec;

    private final double renewIntervalSec;

    private volatile boolean runOnStart;

    private volatile boolean stopped = true;

    private volatile double clockOffset;

    private Double lastNow;

    private ThreadPoolExecutor loopExecutor;

    private ThreadPoolExecutor tickExecutor;

    private ScheduledThreadPoolExecutor renewExecutor;

    private volatile Future<?> loopFuture;

    private final AtomicLong ticks = new AtomicLong();

    private final AtomicLong okTicks = new AtomicLong();

    private final AtomicLong errorTicks = new AtomicLong();

    private final AtomicLong abortedTicks = new AtomicLong();

    private final AtomicLong timedoutTicks = new AtomicLong();

    private final AtomicLong lockMisses = new AtomicLong();

    private final AtomicLong stallRestarts = new AtomicLong();

    private volatile Double lastTickAt;

    private volatile Double lastDurationMs;

    private volatile String lastError;

    // ---- tick lock state (Python TickLock)

    private final Object lockState = new Object();

    private volatile String renewToken;

    private volatile Double renewDeadline;

    private volatile ScheduledFuture<?> renewFuture;

    private final AtomicBoolean lost = new AtomicBoolean();

    private volatile Future<?> currentTick;

    private JobRunner(Builder builder) {
        this.name = Objects.requireNonNull(builder.name, "name");
        this.redis = Objects.requireNonNull(builder.redis, "redis");
        this.instanceId = Objects.requireNonNull(builder.instanceId, "instanceId");
        this.onTick = Objects.requireNonNull(builder.onTick, "onTick");
        this.intervalSec = Math.max(builder.intervalSec, 1);
        this.gatherWindowSec = Math.max(builder.gatherWindowSec, 0.0);
        this.lockTtlSec = builder.lockTtlSec != null
            ? Math.max(builder.lockTtlSec, 1)
            : Math.max(this.intervalSec, LOCK_TTL_FLOOR_SEC);
        // The metadata TTL covers the gather window so candidates do not expire before the draw
        this.metaTtlSec = Math.max(Math.max(META_TTL_FLOOR_SEC, (int) Math.ceil(this.gatherWindowSec) + 2), 1);
        String key = builder.lockKey == null || builder.lockKey.isEmpty() ? "lock:" + this.name : builder.lockKey;
        this.lockKey = stripTrailingColons(key);
        // Validate the lock key at construction (fail fast on keys without a usable hash tag)
        metaStem(this.lockKey);
        this.tickTimeoutSec = builder.tickTimeoutSec;
        this.maxHoldSec = maxHoldFromTickTimeout(builder.tickTimeoutSec);
        this.renewIntervalSec = Math.max(0.2, this.lockTtlSec / 3.0);
        this.runOnStart = builder.runOnStart;
    }

    /**
     * Starts a builder (Python keyword arguments of {@code create_single_leader_job}).
     *
     * @param redis coordination Redis
     * @param instanceId worker id of this process ({@code ctx.instance_id})
     * @param name job name (default lock key {@code lock:{name}})
     * @param onTick tick callback
     * @return the builder
     */
    public static Builder builder(StringRedisTemplate redis, String instanceId, String name, Runnable onTick) {
        return new Builder(redis, instanceId, name, onTick);
    }

    /**
     * Job name.
     *
     * @return the name
     */
    public String name() {
        return name;
    }

    /**
     * Execution lock key.
     *
     * @return the key
     */
    public String lockKey() {
        return lockKey;
    }

    /**
     * Read-only counter snapshot (diagnostics; not an atomic read, momentary inconsistencies are allowed).
     *
     * @return the snapshot with the Python field names
     */
    public Map<String, Object> snapshot() {
        Future<?> task = loopFuture;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("instance_id", instanceId);
        out.put("running", task != null && !task.isDone());
        out.put("ticks", ticks.get());
        out.put("ok_ticks", okTicks.get());
        out.put("error_ticks", errorTicks.get());
        out.put("aborted_ticks", abortedTicks.get());
        out.put("timedout_ticks", timedoutTicks.get());
        out.put("lock_misses", lockMisses.get());
        out.put("stall_restarts", stallRestarts.get());
        out.put("last_tick_at", lastTickAt);
        out.put("last_duration_ms", lastDurationMs);
        out.put("last_error", lastError);
        return out;
    }

    /**
     * Starts the loop. Ignored while a previous loop is still alive (prevents two loops).
     */
    public synchronized void start() {
        Future<?> task = loopFuture;
        if (task != null && !task.isDone()) {
            LOG.warn("JobRunner start ignored, still running: job={} instance={}", name, instanceId);
            return;
        }
        stopped = false;
        loopExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1),
            new NamedThreadFactory("job-" + name));
        tickExecutor = new ThreadPoolExecutor(0, MAX_TICK_THREADS, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
            new NamedThreadFactory("job-" + name + "-tick"));
        renewExecutor = new ScheduledThreadPoolExecutor(1, new NamedThreadFactory("tick-lock-renew-" + name));
        renewExecutor.setRemoveOnCancelPolicy(true);
        loopFuture = loopExecutor.submit(this::runForever);
        LOG.info("JobRunner started: job={} instance={}", name, instanceId);
    }

    /**
     * Stops the loop: interrupts it and waits at most 3 seconds for it to finish.
     */
    public synchronized void stop() {
        stopped = true;
        Future<?> task = loopFuture;
        if (task == null) {
            return;
        }
        task.cancel(true);
        ThreadPoolExecutor loop = loopExecutor;
        if (loop != null) {
            loop.shutdownNow();
            try {
                if (!loop.awaitTermination((long) (STOP_TIMEOUT_SEC * 1000), TimeUnit.MILLISECONDS)) {
                    LOG.warn("JobRunner stop timed out, loop still alive: job={} instance={}", name, instanceId);
                }
            } catch (InterruptedException exc) {
                // The caller of stop() was interrupted: keep the flag so the shutdown sequence sees it
                Thread.currentThread().interrupt();
            }
        }
        if (tickExecutor != null) {
            tickExecutor.shutdownNow();
        }
        if (renewExecutor != null) {
            renewExecutor.shutdownNow();
        }
        LOG.info("JobRunner stopped: job={} instance={}", name, instanceId);
    }

    @Override
    public String toString() {
        return "JobRunner(name=" + name + ", lock_key=" + lockKey + ")";
    }

    // -------------------------------------------------------------- loop (runner.py)

    private void runForever() {
        while (!stopped && !Thread.currentThread().isInterrupted()) {
            try {
                if (!runOnce()) {
                    return;
                }
            } catch (InterruptedException exc) {
                LOG.debug("JobRunner loop cancelled: job={} instance={}", name, instanceId);
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException exc) {
                if (stopped) {
                    LOG.debug("JobRunner loop cancelled: job={} instance={}", name, instanceId);
                    return;
                }
                // Mirrors the Python loop's "except Exception": log, back off, keep the loop alive
                LOG.error("JobRunner loop error: job={} instance={}", name, instanceId, exc);
                try {
                    sleepSeconds(TIME_FAIL_SLEEP_SEC);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * One round of the Python {@code _run_forever} body.
     *
     * @return false when the loop must exit
     */
    private boolean runOnce() throws InterruptedException {
        Double now = syncNow();
        if (stopped) {
            return false;
        }
        if (now == null) {
            return true;
        }
        if (runOnStart) {
            runOnStart = false;
            safeTick(now, now);
            return true;
        }
        if (lastNow != null && now < lastNow) {
            LOG.warn("clock went backwards: job={} last={} now={}", name, lastNow, now);
            now = syncNow();
            if (stopped) {
                return false;
            }
            if (now == null) {
                return true;
            }
        }
        lastNow = now;

        double nextTs = nextFireTime(now);
        if (nextTs <= now) {
            now = syncNow();
            if (stopped) {
                return false;
            }
            if (now == null) {
                return true;
            }
            nextTs = nextFireTime(now);
        }
        double gather = Math.min(gatherWindowSec, Math.max(nextTs - now, 0.0));
        double wakeAt = nextTs - gather;
        if (wakeAt > now) {
            sleepUntil(wakeAt);
        }
        if (stopped) {
            return false;
        }
        // Re-sync after a long sleep so the gather window uses a fresh offset
        long syncT0 = System.nanoTime();
        Double now2 = syncNow();
        double syncCost = (System.nanoTime() - syncT0) / 1e9;
        if (stopped) {
            return false;
        }
        if (now2 == null) {
            return true;
        }
        if (missedFire(now2, nextTs, wakeAt, syncCost)) {
            LOG.info("missed fire, skip tick: job={} planned={} now={} clock_sync_ms={}",
                name, nextTs, now2, String.format(java.util.Locale.ROOT, "%.1f", syncCost * 1000));
            return true;
        }
        safeTick(nextTs, now2);
        return true;
    }

    /**
     * Overslept: this tick does not fire, the next round aligns to the next fire time. The measured cost of
     * the Redis TIME after waking up ({@code slack}) is not oversleeping and is subtracted.
     */
    private boolean missedFire(double now, double plannedFire, double wakeAt, double slack) {
        double wokeAt = now - Math.max(slack, 0.0);
        double following = nextFireTime(plannedFire);
        if (wokeAt >= following) {
            return true;
        }
        return wakeAt < plannedFire && wokeAt > plannedFire;
    }

    private double nextFireTime(double now) {
        return (Math.floor(now / intervalSec) + 1) * intervalSec;
    }

    private void safeTick(double plannedFire, double now) throws InterruptedException {
        Optional<String> claim = tryClaim(plannedFire);
        if (claim.isEmpty()) {
            lockMisses.incrementAndGet();
            LOG.debug("job lock miss: job={} instance={}", name, instanceId);
            return;
        }
        boolean ok = false;
        boolean aborted = false;
        boolean timedOut = false;
        boolean interrupted = false;
        String errorText = null;
        long t0 = System.nanoTime();
        double delayMs = Math.max(0.0, (now - plannedFire) * 1000);
        try {
            TickOutcome outcome = invokeOnTick();
            ok = outcome == TickOutcome.FINISHED;
            aborted = outcome == TickOutcome.ABORTED;
            timedOut = outcome == TickOutcome.TIMED_OUT;
            if (timedOut) {
                LOG.warn("on_tick timed out, aborted this tick: job={} instance={} timeout={}s",
                    name, instanceId, String.format(java.util.Locale.ROOT, "%.3f", tickTimeoutSec));
            }
        } catch (ExecutionException exc) {
            Throwable cause = exc.getCause() == null ? exc : exc.getCause();
            errorText = cause.getClass().getSimpleName() + ": " + (cause.getMessage() == null ? ""
                : cause.getMessage());
            LOG.error("on_tick failed: job={} instance={}", name, instanceId, cause);
        } catch (RejectedExecutionException exc) {
            errorText = exc.getClass().getSimpleName() + ": " + exc.getMessage();
            LOG.error("on_tick failed: job={} instance={}", name, instanceId, exc);
        } catch (InterruptedException exc) {
            interrupted = true;
            aborted = true;
        } finally {
            double durationMs = (System.nanoTime() - t0) / 1e6;
            long tickCount = ticks.incrementAndGet();
            lastTickAt = System.currentTimeMillis() / 1000.0;
            lastDurationMs = durationMs;
            lastError = errorText;
            if (timedOut) {
                timedoutTicks.incrementAndGet();
            } else if (errorText != null) {
                errorTicks.incrementAndGet();
            } else if (aborted) {
                abortedTicks.incrementAndGet();
            } else {
                okTicks.incrementAndGet();
            }
            try {
                releaseIfOwner(claim.get());
            } catch (RuntimeException exc) {
                LOG.error("release after tick failed: job={}", name, exc);
            }
            boolean heartbeat = tickCount % TICK_HEARTBEAT_EVERY == 0;
            boolean notable = !ok || aborted || timedOut || errorText != null || durationMs > TICK_SLOW_MS;
            String line = "tick done: job={} instance={} ok={} aborted={} timed_out={} delay_ms={} "
                + "duration_ms={} ticks={}";
            Object[] args = {name, instanceId, ok, aborted, timedOut,
                String.format(java.util.Locale.ROOT, "%.1f", delayMs),
                String.format(java.util.Locale.ROOT, "%.1f", durationMs), tickCount};
            if (notable || heartbeat) {
                LOG.info(line, args);
            } else {
                LOG.debug(line, args);
            }
        }
        if (interrupted) {
            throw new InterruptedException("job loop interrupted during tick: " + name);
        }
    }

    /** Result of one tick invocation. */
    private enum TickOutcome {
        FINISHED, ABORTED, TIMED_OUT
    }

    /**
     * Runs the business callback on the tick executor; a lost lock cancels it (aborted), the tick timeout
     * cancels it (timed out).
     */
    private TickOutcome invokeOnTick() throws ExecutionException, InterruptedException {
        Future<?> tick = tickExecutor.submit(onTick);
        currentTick = tick;
        if (lost.get()) {
            tick.cancel(true);
        }
        try {
            if (tickTimeoutSec == null) {
                tick.get();
            } else {
                tick.get((long) (tickTimeoutSec * 1000), TimeUnit.MILLISECONDS);
            }
            return TickOutcome.FINISHED;
        } catch (CancellationException exc) {
            LOG.warn("on_tick aborted due to lock lost: job={} instance={}", name, instanceId);
            return TickOutcome.ABORTED;
        } catch (TimeoutException exc) {
            tick.cancel(true);
            return TickOutcome.TIMED_OUT;
        } catch (InterruptedException exc) {
            tick.cancel(true);
            throw exc;
        } finally {
            currentTick = null;
        }
    }

    // -------------------------------------------------------------- clock (clock.py)

    private Double syncNow() throws InterruptedException {
        try {
            Long micros = redis.execute((RedisCallback<Long>) connection ->
                connection.serverCommands().time(TimeUnit.MICROSECONDS));
            if (micros == null) {
                throw new IllegalStateException("redis TIME returned no value");
            }
            clockOffset = micros / 1_000_000.0 - monotonic();
            return clockNow();
        } catch (RuntimeException exc) {
            if (stopped || Thread.currentThread().isInterrupted()) {
                // Cancelled by stop(): Python logs the cancelled TIME at debug and re-raises
                LOG.debug("redis TIME cancelled: job={} instance={}", name, instanceId);
                throw new InterruptedException("redis TIME cancelled: " + name);
            }
            // Mirrors Python "except Exception" around TIME: log, sleep, let the loop start over
            LOG.error("redis TIME failed: job={} instance={}", name, instanceId, exc);
            sleepSeconds(TIME_FAIL_SLEEP_SEC);
            return null;
        }
    }

    private double clockNow() {
        return monotonic() + clockOffset;
    }

    private static double monotonic() {
        return System.nanoTime() / 1e9;
    }

    private void sleepUntil(double target) throws InterruptedException {
        if (stopped) {
            return;
        }
        double delay = target - clockNow();
        if (delay <= 0) {
            return;
        }
        sleepSeconds(delay);
    }

    private static void sleepSeconds(double seconds) throws InterruptedException {
        if (seconds > 0) {
            TimeUnit.MICROSECONDS.sleep((long) (seconds * 1_000_000));
        }
    }

    // -------------------------------------------------------------- coordinator (single_leader.py)

    /**
     * Derived key stem of candidates/winner: guarantees both keys share a slot (Redis Cluster two-key Lua).
     * A key with a non-empty closed hash tag is used as is; a plain key without braces is wrapped in braces;
     * anything else is rejected.
     *
     * @param lockKey execution lock key
     * @return the stem
     * @throws IllegalArgumentException when no non-empty hash tag can be built
     */
    static String metaStem(String lockKey) {
        if (META_TAG_RE.matcher(lockKey).find()) {
            return lockKey;
        }
        if (!lockKey.isEmpty() && !lockKey.contains("{") && !lockKey.startsWith("}")) {
            return "{" + lockKey + "}";
        }
        throw new IllegalArgumentException("invalid lock_key '" + lockKey + "': cannot build a non-empty hash tag "
            + "(the candidates/winner two-key Lua needs one slot); use a key like <prefix>{domain} or a plain key "
            + "without braces");
    }

    private Optional<String> tryClaim(double plannedFire) throws InterruptedException {
        long epoch = (long) plannedFire;
        String stem = metaStem(lockKey);
        String candKey = stem + ":candidates:" + epoch;
        String winnerKey = stem + ":winner:" + epoch;

        enroll(candKey);
        // Enrolling took time: compute the remainder on the aligned clock to avoid sleeping past T
        double delay = plannedFire - clockNow();
        if (delay > 0) {
            sleepSeconds(delay);
        }
        // Refresh the TTL once more before the draw (a wide window or jitter could expire the candidates)
        enroll(candKey);

        String winner = elect(winnerKey, candKey);
        if (winner == null) {
            LOG.debug("no candidates for epoch={} instance={}", epoch, instanceId);
            return Optional.empty();
        }
        if (!winner.equals(instanceId)) {
            LOG.debug("not elected: epoch={} instance={} winner={}", epoch, instanceId, winner);
            return Optional.empty();
        }
        Optional<String> token = tryAcquire();
        if (token.isEmpty()) {
            LOG.warn("elected but lock busy: epoch={} instance={} key={}", epoch, instanceId, lockKey);
            return Optional.empty();
        }
        startRenew(token.get());
        LOG.debug("single_leader claimed: epoch={} instance={} key={}", epoch, instanceId, lockKey);
        return token;
    }

    private void enroll(String candKey) {
        RedisCompat.evalOrWatch(redis,
            () -> redis.execute(ENROLL_LUA, List.of(candKey), instanceId, String.valueOf(metaTtlSec)),
            () -> enrollWatch(candKey),
            "enroll:" + candKey);
    }

    /** WATCH form of enroll: a plain MULTI (SADD + EXPIRE in one transaction, idempotent write set). */
    private Long enrollWatch(String candKey) {
        List<Object> resp = redis.execute(new SessionCallback<List<Object>>() {
            @Override
            @SuppressWarnings("unchecked")
            public <K, V> List<Object> execute(RedisOperations<K, V> operations) {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                ops.multi();
                ops.opsForSet().add(candKey, instanceId);
                ops.expire(candKey, Duration.ofSeconds(metaTtlSec));
                return ops.exec();
            }
        });
        if (resp == null || resp.isEmpty() || resp.get(0) == null) {
            return 0L;
        }
        return ((Number) resp.get(0)).longValue();
    }

    private String elect(String winnerKey, String candKey) {
        return RedisCompat.evalOrWatch(redis,
            () -> redis.execute(ELECT_LUA, List.of(winnerKey, candKey), String.valueOf(metaTtlSec)),
            () -> electWatch(winnerKey, candKey),
            "elect:" + winnerKey);
    }

    /**
     * WATCH form of the draw: WATCH both keys, re-read the winner (return it when set), SRANDMEMBER, MULTI
     * SET NX EX, EXEC. A concurrent decision aborts EXEC; the retry re-reads the existing winner.
     */
    private String electWatch(String winnerKey, String candKey) {
        for (int attempt = 0; attempt < ELECT_WATCH_ATTEMPTS; attempt++) {
            ElectAttempt result = redis.execute(new SessionCallback<ElectAttempt>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> ElectAttempt execute(RedisOperations<K, V> operations) {
                    RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                    ops.watch(List.of(winnerKey, candKey));
                    String existing = ops.opsForValue().get(winnerKey);
                    if (existing != null) {
                        ops.unwatch();
                        return new ElectAttempt(true, existing);
                    }
                    String pick = ops.opsForSet().randomMember(candKey);
                    if (pick == null) {
                        ops.unwatch();
                        return new ElectAttempt(true, null);
                    }
                    ops.multi();
                    ops.opsForValue().setIfAbsent(winnerKey, pick, Duration.ofSeconds(metaTtlSec));
                    List<Object> resp = ops.exec();
                    if (RedisCompat.execAborted(resp)) {
                        return new ElectAttempt(false, null);
                    }
                    if (Boolean.TRUE.equals(resp.get(0))) {
                        return new ElectAttempt(true, pick);
                    }
                    // Defensive: NX did not land, read back the writer
                    return new ElectAttempt(true, ops.opsForValue().get(winnerKey));
                }
            });
            if (result != null && result.done()) {
                return result.winner();
            }
            try {
                sleepSeconds(RedisCompat.backoffDelay(attempt, 1.0, 10.0));
            } catch (InterruptedException exc) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // Retries exhausted (extreme contention): read back the current state
        return redis.opsForValue().get(winnerKey);
    }

    /** One WATCH draw attempt: {@code done=false} means the transaction was aborted and must be retried. */
    private record ElectAttempt(boolean done, String winner) {
    }

    // -------------------------------------------------------------- tick lock (lock.py)

    private static Double maxHoldFromTickTimeout(Double tickTimeoutSec) {
        if (tickTimeoutSec == null) {
            return null;
        }
        return Math.max(tickTimeoutSec, 0.0) + MAX_HOLD_SLACK_SEC;
    }

    private String newToken() {
        return name + ":" + instanceId + ":" + UUID.randomUUID();
    }

    private Optional<String> tryAcquire() {
        String token = newToken();
        Boolean ok = redis.opsForValue().setIfAbsent(lockKey, token, Duration.ofSeconds(lockTtlSec));
        if (Boolean.TRUE.equals(ok)) {
            lost.set(false);
            LOG.debug("tick lock acquired: key={} token={}", lockKey, token);
            return Optional.of(token);
        }
        LOG.debug("tick lock miss: key={}", lockKey);
        return Optional.empty();
    }

    private boolean renewOnce(String token) {
        Long result = RedisCompat.evalOrWatch(redis,
            () -> redis.execute(RENEW_IF_OWNER_LUA, List.of(lockKey), token, String.valueOf(lockTtlSec)),
            () -> RedisCompat.watchCas(redis, lockKey, token,
                ops -> ops.expire(lockKey, Duration.ofSeconds(lockTtlSec)))
                .map(resp -> truthy(resp.get(0)) ? 1L : 0L).orElse(0L),
            "tick_renew:" + lockKey);
        return result != null && result == 1L;
    }

    private void startRenew(String token) {
        synchronized (lockState) {
            stopRenew();
            renewToken = token;
            renewDeadline = maxHoldSec == null ? null : monotonic() + maxHoldSec;
            lost.set(false);
            long periodMicros = (long) (renewIntervalSec * 1_000_000);
            renewFuture = renewExecutor.scheduleAtFixedRate(() -> renewTick(token), periodMicros, periodMicros,
                TimeUnit.MICROSECONDS);
        }
    }

    private void stopRenew() {
        synchronized (lockState) {
            ScheduledFuture<?> task = renewFuture;
            renewFuture = null;
            renewToken = null;
            renewDeadline = null;
            if (task != null) {
                task.cancel(false);
            }
        }
    }

    /**
     * One fixed-rate renewal: exits when the token changed, marks the lock lost on the hard hold limit, on two
     * consecutive errors or when the lock is no longer ours.
     */
    private void renewTick(String token) {
        if (!token.equals(renewToken)) {
            cancelRenewFor(token);
            return;
        }
        if (hitMaxHold(token)) {
            return;
        }
        Boolean ok = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                ok = renewOnce(token);
                break;
            } catch (RuntimeException exc) {
                if (attempt == 0) {
                    LOG.warn("tick lock renew error, retrying once: key={} token={}", lockKey, token, exc);
                    continue;
                }
                // Two consecutive failures: treat as lost so the business code does not think it holds the lock
                LOG.error("tick lock renew error: key={} token={}", lockKey, token, exc);
                markLost("renew_error", token);
                return;
            }
        }
        if (!token.equals(renewToken)) {
            return;
        }
        if (!Boolean.TRUE.equals(ok)) {
            markLost("renew_not_owner", token);
            return;
        }
        LOG.debug("tick lock renewed: key={}", lockKey);
    }

    private boolean hitMaxHold(String token) {
        Double deadline = renewDeadline;
        if (deadline == null || monotonic() < deadline) {
            return false;
        }
        LOG.warn("tick lock renew hit max hold: key={} token={} max_hold_sec={}", lockKey, token, maxHoldSec);
        markLost("renew_max_hold", token);
        return true;
    }

    private void markLost(String reason, String token) {
        lost.set(true);
        LOG.warn("tick lock lost: key={} token={} reason={}", lockKey, token, reason);
        cancelRenewFor(token);
        Future<?> tick = currentTick;
        if (tick != null) {
            tick.cancel(true);
        }
    }

    private void cancelRenewFor(String token) {
        synchronized (lockState) {
            ScheduledFuture<?> task = renewFuture;
            if (task != null && (renewToken == null || token.equals(renewToken))) {
                task.cancel(false);
                renewFuture = null;
            }
        }
    }

    /**
     * Stops renewal first, then deletes the lock only while it still holds our token. An in-flight renewal
     * that completes after the delete is harmless: its owner check fails on the missing key.
     */
    private boolean releaseIfOwner(String token) {
        stopRenew();
        Long result = RedisCompat.evalOrWatch(redis,
            () -> redis.execute(RELEASE_IF_OWNER_LUA, List.of(lockKey), token),
            () -> RedisCompat.watchCas(redis, lockKey, token, ops -> ops.delete(lockKey))
                .map(resp -> truthy(resp.get(0)) ? 1L : 0L).orElse(0L),
            "tick_release:" + lockKey);
        return result != null && result == 1L;
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.longValue() != 0;
        }
        return value != null;
    }

    // -------------------------------------------------------------- helpers

    private static String stripTrailingColons(String key) {
        int end = key.length();
        while (end > 0 && key.charAt(end - 1) == ':') {
            end--;
        }
        return key.substring(0, end);
    }

    private static <T> DefaultRedisScript<T> script(String file, Class<T> resultType) {
        DefaultRedisScript<T> script = new DefaultRedisScript<>();
        script.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/periodic/" + file)));
        script.setResultType(resultType);
        return script;
    }

    /** Named daemon threads for the job executors. */
    private static final class NamedThreadFactory implements ThreadFactory {
        private final String prefix;

        private final AtomicInteger counter = new AtomicInteger();

        NamedThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + "-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    /**
     * Keyword arguments of {@code create_single_leader_job}.
     *
     * @since 2026-12-18
     */
    public static final class Builder {
        private final StringRedisTemplate redis;

        private final String instanceId;

        private final String name;

        private final Runnable onTick;

        private int intervalSec = 1;

        private double gatherWindowSec = DEFAULT_GATHER_WINDOW_SEC;

        private String lockKey = "";

        private boolean runOnStart;

        private Double tickTimeoutSec;

        private Integer lockTtlSec;

        private Builder(StringRedisTemplate redis, String instanceId, String name, Runnable onTick) {
            this.redis = redis;
            this.instanceId = instanceId;
            this.name = name;
            this.onTick = onTick;
        }

        /**
         * Interval between fires (seconds, at least 1).
         *
         * @param value interval
         * @return this builder
         */
        public Builder intervalSec(int value) {
            this.intervalSec = value;
            return this;
        }

        /**
         * Gather window before each fire (seconds).
         *
         * @param value window
         * @return this builder
         */
        public Builder gatherWindowSec(double value) {
            this.gatherWindowSec = value;
            return this;
        }

        /**
         * Execution lock key; empty uses {@code lock:{name}}.
         *
         * @param value key
         * @return this builder
         */
        public Builder lockKey(String value) {
            this.lockKey = value;
            return this;
        }

        /**
         * Run one tick right after start (tests).
         *
         * @param value flag
         * @return this builder
         */
        public Builder runOnStart(boolean value) {
            this.runOnStart = value;
            return this;
        }

        /**
         * Upper bound of one tick (seconds); {@code null} means unbounded.
         *
         * @param value timeout
         * @return this builder
         */
        public Builder tickTimeoutSec(Double value) {
            this.tickTimeoutSec = value;
            return this;
        }

        /**
         * Execution lock lease (seconds); {@code null} uses {@code max(interval, 10)}.
         *
         * @param value lease
         * @return this builder
         */
        public Builder lockTtlSec(Integer value) {
            this.lockTtlSec = value;
            return this;
        }

        /**
         * Builds the runner (not started).
         *
         * @return the runner
         * @throws IllegalArgumentException for a lock key without a usable hash tag
         */
        public JobRunner build() {
            return new JobRunner(this);
        }
    }
}
