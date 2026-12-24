/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.controller.a2a;

import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRuntimeHooks;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.EventQueue;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.A2AErrorCodes;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Re-enters the existing A2A task event pipeline for a callback continuation.
 *
 * <p>When the continuation is rejected by the task admission gate (transient
 * overload), it is retried with exponential backoff on a dedicated single-thread
 * scheduler instead of being dropped. The retry budget bounds the total window
 * (1s + 2s + 4s + 8s + 16s); once exhausted the continuation is abandoned and the
 * parent task stays in INPUT_REQUIRED until the client resumes it manually.
 *
 * @since 0.1.0
 */
public class A2ATaskContinuation {
    /**
     * Base delay for the exponential backoff; package-private for tests.
     */
    static final long DEFAULT_RETRY_BASE_DELAY_MS = 1000L;

    private static final Logger log = LoggerFactory.getLogger(A2ATaskContinuation.class);

    private static final String PARENT_TASK_ID = "runtime.parentTaskId";

    private static final String REMOTE_BATCH_ID = "runtime.remoteBatchId";

    private static final Duration INPUT_REQUIRED_WAIT = Duration.ofSeconds(10);

    private static final long INPUT_REQUIRED_POLL_MS = 20L;

    private static final int MAX_ADMISSION_RETRIES = 5;

    private static final String PRE_CLAIMED = "runtime.a2a.preClaimed";

    private static final String ROUND_TOKEN = "runtime.a2a.executionRoundId";

    private static final String REMOTE_TOOL_INPUTS = "runtime.remoteToolInputs";

    private static final String CORRELATION_METADATA = "runtime.a2a.correlationId";

    /** Backoff jitter ratio (±20%) — prevents lockstep retries across instances. */
    private static final double RETRY_JITTER_RATIO = 0.2;

    private final TaskStore taskStore;

    private final QueueManager queueManager;

    private final ObjectProvider<A2AAgentExecutor> agentExecutorProvider;

    private final Executor executor;

    private final long retryBaseDelayMs;

    /**
     * Dispatches retry attempts after a delay on a single daemon thread.
     * Re-submits work to the shared executor; CallerRunsPolicy may run the
     * continuation on this thread when that executor is saturated.
     */
    private final ScheduledExecutorService retryScheduler;

    private final boolean isRetrySchedulerOwned;

    private final Object lifecycleLock = new Object();

    private final Set<ScheduledFuture<?>> pendingRetries = new HashSet<>();

    private final Set<String> activeInputs = ConcurrentHashMap.newKeySet();

    private final Set<String> inputWakeups = ConcurrentHashMap.newKeySet();

    private volatile boolean isStopped;

    /**
     * Continuation markers with the number of admission retries used so far.
     */
    private final ConcurrentHashMap<String, AtomicInteger> activeContinuations = new ConcurrentHashMap<>();

    private volatile AsyncRuntimeHooks asyncHooks;

    private volatile boolean isAsyncDelegationEnabled;

    private volatile Executor asyncExecutor;

    /**
     * Creates the continuation adapter with the default retry backoff.
     *
     * @param taskStore the A2A task store
     * @param queueManager the SDK queue manager
     * @param agentExecutorProvider lazy agent executor provider to avoid a bean cycle
     * @param executor the shared execution pool for continuation attempts
     */
    public A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor) {
        this(taskStore, queueManager, agentExecutorProvider, executor, DEFAULT_RETRY_BASE_DELAY_MS);
    }

    /**
     * Creates a target-local continuation that borrows a process retry scheduler.
     *
     * @param taskStore final target store
     * @param queueManager target queues
     * @param agentExecutorProvider fixed local provider, bound before startup
     * @param executor shared execution pool
     * @param retryScheduler process-owned retry scheduler
     */
    public A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor,
            ScheduledExecutorService retryScheduler) {
        this(taskStore, queueManager, agentExecutorProvider, executor, DEFAULT_RETRY_BASE_DELAY_MS, retryScheduler,
                false);
    }

    /**
     * Creates the continuation adapter with a configurable retry backoff base delay.
     *
     * @param taskStore the A2A task store
     * @param queueManager the SDK queue manager
     * @param agentExecutorProvider lazy agent executor provider to avoid a bean cycle
     * @param executor the shared execution pool for continuation attempts
     * @param retryBaseDelayMs base delay in milliseconds for the exponential backoff
     */
    A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor, long retryBaseDelayMs) {
        this(taskStore, queueManager, agentExecutorProvider, executor, retryBaseDelayMs,
                new ScheduledThreadPoolExecutor(1, new RetryThreadFactory()), true);
    }

    private A2ATaskContinuation(TaskStore taskStore, QueueManager queueManager,
            ObjectProvider<A2AAgentExecutor> agentExecutorProvider, Executor executor, long retryBaseDelayMs,
            ScheduledExecutorService retryScheduler, boolean isRetrySchedulerOwned) {
        this.taskStore = taskStore;
        this.queueManager = queueManager;
        this.agentExecutorProvider = agentExecutorProvider;
        this.executor = executor;
        this.retryBaseDelayMs = retryBaseDelayMs;
        this.retryScheduler = retryScheduler;
        this.isRetrySchedulerOwned = isRetrySchedulerOwned;
    }

    /**
     * Binds the orchestrator-provided async runtime hooks. Hooks stay null in sync
     * mode, keeping the legacy continuation path untouched.
     *
     * @param hooks async runtime hooks
     */
    public void setAsyncHooks(AsyncRuntimeHooks hooks) {
        this.asyncHooks = hooks;
    }

    /**
     * Configures the async continuation dispatch executor.
     *
     * @param isEnabled whether async delegation is enabled
     * @param asyncExecutor executor for async continuation work
     */
    public void configureAsyncDelegation(boolean isEnabled, Executor asyncExecutor) {
        this.isAsyncDelegationEnabled = isEnabled;
        if (asyncExecutor != null) {
            this.asyncExecutor = asyncExecutor;
        }
    }

    /**
     * Schedules a single parent task continuation without adding an inbound message.
     *
     * @param request trusted request restored from the remote batch shadow
     */
    public void submit(ServeRequest request) {
        if (isStopped) {
            return;
        }
        boolean isAsync = isAsyncContinuationRequest(request);
        String taskId;
        String batchId;
        if (isAsync) {
            taskId = metadataString(request, PARENT_TASK_ID);
            batchId = metadataString(request, REMOTE_BATCH_ID);
            if (taskId.isBlank() || batchId.isBlank()) {
                log.warn("Skipping async continuation without parent task/batch id");
                return;
            }
            if (!isAsyncDelegationEnabled || asyncHooks == null) {
                log.warn("Async continuation rejected: async delegation is not enabled taskId={} batchId={}",
                        taskId, batchId);
                return;
            }
        } else {
            Object value = request == null || request.getMetadata() == null
                    ? null
                    : request.getMetadata().get(PARENT_TASK_ID);
            if (!(value instanceof String id) || id.isBlank()) {
                log.warn("Skipping A2A callback continuation without parent task id");
                return;
            }
            taskId = id;
            batchId = String.valueOf(request.getMetadata().getOrDefault(REMOTE_BATCH_ID, ""));
        }
        dispatch(new ContinuationKey(taskId, batchId, taskId + ":" + batchId), request, isAsync, true);
    }

    /**
     * Async continuation entry kept as a thin delegate for compatibility.
     *
     * @param request pre-claimed continuation request restored from the shadow
     */
    public void submitAsync(ServeRequest request) {
        submit(request);
    }

    private void dispatch(ContinuationKey key, ServeRequest request, boolean isAsync, boolean shouldDedupe) {
        if (isStopped) {
            activeContinuations.remove(key.continuationId());
            return;
        }
        if (shouldDedupe && activeContinuations.putIfAbsent(key.continuationId(), new AtomicInteger()) != null) {
            log.debug("Skipping duplicate {} continuation taskId={} batchId={}", isAsync ? "async" : "A2A callback",
                    key.taskId(), key.batchId());
            return;
        }
        Executor target = isAsync && asyncExecutor != null ? asyncExecutor : executor;
        // CallerRunsPolicy may execute the entire continuation here. Never hold
        // the lifecycle lock across submission; continueTask rechecks shutdown.
        try {
            target.execute(() -> continueTask(key, request, isAsync));
        } catch (RejectedExecutionException ex) {
            activeContinuations.remove(key.continuationId());
            if (isAsync) {
                releasePreClaimedResume(key.taskId(), key.batchId(), request);
                log.warn("Async continuation executor rejected taskId={} batchId={}", key.taskId(), key.batchId(), ex);
            } else {
                log.warn("A2A callback continuation was rejected taskId={}", key.taskId(), ex);
            }
        }
    }

    private void continueTask(ContinuationKey key, ServeRequest request, boolean isAsync) {
        if (isStopped) {
            activeContinuations.remove(key.continuationId());
            return;
        }
        boolean isRetryPending = false;
        try {
            Optional<ContinuationTarget> target = prepareContinuation(key, request, isAsync);
            if (target.isEmpty()) {
                return;
            }
            isRetryPending = dispatchContinuation(target.get(), key, request, isAsync);
        } finally {
            if (!isRetryPending) {
                activeContinuations.remove(key.continuationId());
            }
        }
    }

    private Optional<ContinuationTarget> prepareContinuation(ContinuationKey key, ServeRequest request,
            boolean isAsync) {
        try {
            return isAsync
                    ? prepareAsyncContinuation(key.taskId(), key.batchId(), request)
                    : prepareSyncContinuation(key.taskId());
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException error) {
            if (isAsync) {
                log.warn("Async continuation failed taskId={} batchId={}", key.taskId(), key.batchId(), error);
                releasePreClaimedResume(key.taskId(), key.batchId(), request);
                return Optional.empty();
            }
            throw error;
        }
    }

    private boolean dispatchContinuation(ContinuationTarget target, ContinuationKey key, ServeRequest request,
            boolean isAsync) {
        try {
            target.agentExecutor().continueTask(target.context(), request,
                    new AgentEmitter(target.context(), target.queue()));
            return false;
        } catch (A2AError error) {
            return handleContinuationRejection(error, key, request, isAsync);
        } catch (IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException error) {
            if (isAsync) {
                log.warn("Async continuation dispatch failed taskId={} batchId={}", key.taskId(), key.batchId(), error);
                releasePreClaimedResume(key.taskId(), key.batchId(), request);
                return false;
            }
            log.warn("A2A callback continuation failed taskId={}", key.taskId(), error);
            throw error;
        } finally {
            target.queue().close(false, true);
        }
    }

    private boolean handleContinuationRejection(A2AError error, ContinuationKey key, ServeRequest request,
            boolean isAsync) {
        if (isAsync) {
            log.warn("Async continuation rejected taskId={} batchId={} code={} message={}", key.taskId(), key.batchId(),
                    error.getCode(), error.getMessage());
            releasePreClaimedResume(key.taskId(), key.batchId(), request);
            return false;
        }
        if (isAdmissionRejection(error)) {
            // scheduleRetry logs its own outcome (retry scheduled or budget exhausted)
            return scheduleRetry(key, request);
        }
        log.warn("A2A callback continuation rejected taskId={} code={} message={}", key.taskId(), error.getCode(),
                error.getMessage());
        return false;
    }

    private Optional<ContinuationTarget> prepareSyncContinuation(String taskId) {
        Optional<Task> task = awaitInputRequired(taskId);
        if (task.isEmpty()) {
            log.warn("A2A callback continuation parent is unavailable or not resumable taskId={}", taskId);
            return Optional.empty();
        }
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (agentExecutor == null) {
            log.warn("A2A callback continuation has no agent executor taskId={}", taskId);
            return Optional.empty();
        }
        return Optional.of(buildTarget(task.get(), agentExecutor));
    }

    private Optional<ContinuationTarget> prepareAsyncContinuation(String taskId, String batchId,
            ServeRequest request) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks == null) {
            return Optional.empty();
        }
        String roundToken = metadataString(request, ROUND_TOKEN);
        Task parent;
        try (AsyncParentGate.Permit permit = hooks.parentGate().acquire(taskId)) {
            Optional<AsyncRoundSnapshot> snapshotOpt = hooks.roundSnapshot(taskId);
            if (snapshotOpt.isEmpty()) {
                log.warn("Async continuation shadow missing; refusing normal execution fallback taskId={} batchId={}",
                        taskId, batchId);
                releasePreClaimedResume(taskId, batchId, request);
                return Optional.empty();
            }
            AsyncRoundSnapshot snapshot = snapshotOpt.get();
            parent = taskStore.get(taskId);
            String rejectCode = RemoteAsyncDelegationSink.asyncContinuationRejectCode(snapshot, batchId, roundToken,
                    hooks.isPreClaimedResume(request, batchId),
                    RemoteAsyncDelegationSink.parentTaskMatchesBatch(parent, batchId));
            if (!rejectCode.isEmpty()) {
                log.warn("Async continuation rejected taskId={} batchId={} reason={} state={}", taskId, batchId,
                        rejectCode, snapshot.state());
                releasePreClaimedResume(taskId, batchId, request);
                return Optional.empty();
            }
            if (!validateTargetedMembers(request, snapshot)) {
                log.warn("Async continuation member correlation mismatch taskId={} batchId={}", taskId, batchId);
                releasePreClaimedResume(taskId, batchId, request);
                return Optional.empty();
            }
            if (parent == null || parent.status() == null
                    || parent.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED) {
                log.warn("Async continuation parent is unavailable or not resumable taskId={} batchId={}", taskId,
                        batchId);
                releasePreClaimedResume(taskId, batchId, request);
                return Optional.empty();
            }
        }
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (agentExecutor == null) {
            log.warn("Async continuation has no agent executor taskId={} batchId={}", taskId, batchId);
            releasePreClaimedResume(taskId, batchId, request);
            return Optional.empty();
        }
        return Optional.of(buildTarget(parent, agentExecutor));
    }

    private ContinuationTarget buildTarget(Task parent, A2AAgentExecutor agentExecutor) {
        RequestContext context = new RequestContext.Builder().setTaskId(parent.id())
                .setContextId(parent.contextId()).setTask(parent).build();
        EventQueue queue = queueManager.createOrTap(parent.id());
        return new ContinuationTarget(agentExecutor, context, queue);
    }

    private void releasePreClaimedResume(String taskId, String batchId, ServeRequest request) {
        AsyncRuntimeHooks hooks = asyncHooks;
        if (hooks != null) {
            hooks.releasePreClaimedResume(taskId, batchId, metadataString(request, ROUND_TOKEN));
        }
    }

    private record ContinuationKey(String taskId, String batchId, String continuationId) {
    }

    private record ContinuationTarget(A2AAgentExecutor agentExecutor, RequestContext context, EventQueue queue) {
    }

    private static boolean validateTargetedMembers(ServeRequest request, AsyncRoundSnapshot snapshot) {
        Object rawInputs = request.getMetadata() == null ? null : request.getMetadata().get(REMOTE_TOOL_INPUTS);
        if (!(rawInputs instanceof Map<?, ?> inputs) || inputs.isEmpty()) {
            return true;
        }
        Set<String> toolCallIds = new HashSet<>();
        for (Object key : inputs.keySet()) {
            toolCallIds.add(String.valueOf(key));
        }
        String rejectCode = RemoteAsyncDelegationSink.targetedMemberRejectCode(snapshot, toolCallIds,
                toolCallId -> metadataString(request, CORRELATION_METADATA), false);
        return rejectCode.isEmpty();
    }

    private static boolean isAsyncContinuationRequest(ServeRequest request) {
        if (request == null || request.getMetadata() == null) {
            return false;
        }
        return !metadataString(request, PRE_CLAIMED).isBlank()
                || !metadataString(request, ROUND_TOKEN).isBlank();
    }

    private static String metadataString(ServeRequest request, String key) {
        if (request == null || request.getMetadata() == null) {
            return "";
        }
        Object value = request.getMetadata().get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Publishes a parent task input-required status update through the existing SDK main queue
     * and event-bus processor when the parent task still has an active main queue.
     *
     * <p>No queue is created when the main queue is absent or closed; the main queue is never
     * closed here. Failures are logged and never thrown to the caller.</p>
     *
     * @param task parent task snapshot
     * @param message input-required status message carrying prompt and metadata
     */
    public void publishParentInputRequired(Task task, Message message) {
        if (task == null || task.id() == null || task.id().isBlank() || message == null || queueManager == null) {
            return;
        }
        try {
            EventQueue mainQueue = queueManager.get(task.id());
            if (mainQueue == null || mainQueue.isClosed()) {
                return;
            }
            RequestContext context = new RequestContext.Builder().setTaskId(task.id())
                    .setContextId(task.contextId()).setTask(task).build();
            new AgentEmitter(context, mainQueue).requiresInput(message);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Failed to publish parent input-required event taskId={}", task.id(), ex);
        }
    }

    /**
     * Wakes the existing executor for task-bound deferred input. Unlike callback
     * continuation this does not inspect remote batches or fabricate their results.
     *
     * @param request accepted input carrying its bound parent task ID
     */
    public void submitInput(ServeRequest request) {
        Object raw = request.getMetadata().get(PARENT_TASK_ID);
        if (isStopped || !(raw instanceof String taskId) || taskId.isBlank()) {
            return;
        }
        synchronized (lifecycleLock) {
            if (isStopped) {
                return;
            }
            if (activeInputs.add(taskId)) {
                // Never let CallerRunsPolicy execute business on the ingress receipt thread.
                scheduleInput(taskId, request, 0, 0);
            } else {
                inputWakeups.add(taskId);
            }
        }
    }

    private void dispatchInput(String taskId, ServeRequest request, int attempt) {
        if (isStopped) {
            return;
        }
        try {
            executor.execute(() -> deliverInput(taskId, request, attempt));
        } catch (RejectedExecutionException rejected) {
            retryInput(taskId, request, attempt);
        }
    }

    private void deliverInput(String taskId, ServeRequest request, int attempt) {
        A2AAgentExecutor agentExecutor = agentExecutorProvider.getIfAvailable();
        if (isStopped || agentExecutor == null || !agentExecutor.hasDeferredInput(request, taskId)) {
            finishInput(taskId, request, true);
            return; // Active owner consumes it, or wakes us again after completing projection.
        }
        Task task = taskStore.get(taskId);
        if (task == null || task.status() == null || task.status().state().isFinal()) {
            agentExecutor.discardDeferredInput(request, taskId);
            finishInput(taskId, request, false);
            return;
        }
        if (task.status().state() != TaskState.TASK_STATE_INPUT_REQUIRED) {
            retryInput(taskId, request, attempt);
            return;
        }
        RequestContext context = new RequestContext.Builder().setTaskId(taskId).setContextId(task.contextId())
                .setTask(task).build();
        EventQueue queue = queueManager.createOrTap(taskId);
        boolean shouldRetry = false;
        boolean isDelivered = false;
        try {
            agentExecutor.executeDeferred(context, request, new AgentEmitter(context, queue));
            isDelivered = true;
        } catch (A2AError error) {
            if (isAdmissionRejection(error)) {
                shouldRetry = true;
                retryInput(taskId, request, attempt);
            } else {
                log.warn("Deferred input rejected taskId={}", taskId, error);
            }
        } catch (IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException error) {
            log.warn("Deferred input dispatch failed taskId={}", taskId, error);
        } finally {
            queue.close(false, true);
            if (!shouldRetry) {
                finishInput(taskId, request, isDelivered);
            }
        }
    }

    private void finishInput(String taskId, ServeRequest request, boolean isDelivered) {
        synchronized (lifecycleLock) {
            activeInputs.remove(taskId);
            boolean shouldWake = inputWakeups.remove(taskId);
            // Release may request another dispatch while the current delivery is still active.
            if (isDelivered && shouldWake) {
                submitInput(request);
            }
        }
    }

    private void retryInput(String taskId, ServeRequest request, int attempt) {
        if (attempt >= MAX_ADMISSION_RETRIES) {
            finishInput(taskId, request, false);
            log.warn("Deferred input remains pending after dispatch retries taskId={}; client may resubmit", taskId);
            return;
        }
        scheduleInput(taskId, request, attempt + 1, retryBaseDelayMs << attempt);
    }

    private void scheduleInput(String taskId, ServeRequest request, int attempt, long delayMs) {
        synchronized (lifecycleLock) {
            if (isStopped) {
                activeInputs.remove(taskId);
                return;
            }
            final ScheduledFuture<?>[] scheduled = new ScheduledFuture<?>[1];
            try {
                scheduled[0] = retryScheduler.schedule(() -> {
                    synchronized (lifecycleLock) {
                        pendingRetries.remove(scheduled[0]);
                    }
                    dispatchInput(taskId, request, attempt);
                }, delayMs, TimeUnit.MILLISECONDS);
                pendingRetries.add(scheduled[0]);
            } catch (RejectedExecutionException rejected) {
                finishInput(taskId, request, false);
                log.warn("Deferred input scheduler unavailable taskId={}; client may resubmit", taskId);
            }
        }
    }

    /**
     * Stops the retry scheduler and discards pending retries. Continuations that
     * are already running on the shared executor are not interrupted.
     */
    public void shutdown() {
        synchronized (lifecycleLock) {
            isStopped = true;
            pendingRetries.forEach(future -> future.cancel(false));
            pendingRetries.clear();
            activeContinuations.clear();
            activeInputs.clear();
            inputWakeups.clear();
            if (isRetrySchedulerOwned) {
                retryScheduler.shutdownNow();
            }
        }
    }

    /**
     * Schedules a delayed re-dispatch for an admission-rejected continuation.
     *
     * <p>The continuation marker is kept while a retry is pending so duplicate
     * submissions stay suppressed. Each retry re-validates the parent task state
     * via {@link #awaitInputRequired}, aborting safely if the task was resumed
     * or finalized by someone else meanwhile.
     *
     * @param key the continuation identity
     * @param request the serve request to re-dispatch
     * @return {@code true} if a retry was scheduled; {@code false} if the retry
     *         budget was exhausted or the scheduler is shutting down
     */
    private boolean scheduleRetry(ContinuationKey key, ServeRequest request) {
        AtomicInteger retries = activeContinuations.get(key.continuationId());
        if (retries == null) {
            return false;
        }
        int attempt = retries.incrementAndGet();
        if (attempt > MAX_ADMISSION_RETRIES) {
            activeContinuations.remove(key.continuationId());
            log.warn(
                    "A2A callback continuation dropped after {} admission retries taskId={} batchId={} "
                            + "conversationId={} -- parent task stays in INPUT_REQUIRED until client resume",
                    MAX_ADMISSION_RETRIES, key.taskId(), key.batchId(), request.getConversationId());
            return false;
        }
        long baseDelayMs = retryBaseDelayMs << (attempt - 1);
        long delayMs = withRetryJitter(baseDelayMs);
        log.info("A2A callback continuation deferred by admission control, retry scheduled taskId={} batchId={} "
                + "attempt={} delayMs={}", key.taskId(), key.batchId(), attempt, delayMs);
        synchronized (lifecycleLock) {
            if (isStopped) {
                return false;
            }
            try {
                ScheduledFuture<?>[] scheduled = new ScheduledFuture<?>[1];
                scheduled[0] = retryScheduler.schedule(() -> {
                    synchronized (lifecycleLock) {
                        pendingRetries.remove(scheduled[0]);
                    }
                    dispatch(key, request, false, false);
                }, delayMs, TimeUnit.MILLISECONDS);
                pendingRetries.add(scheduled[0]);
                return true;
            } catch (RejectedExecutionException ex) {
                activeContinuations.remove(key.continuationId());
                log.warn("A2A callback continuation retry scheduling failed during shutdown taskId={}", key.taskId(),
                        ex);
                return false;
            }
        }
    }

    private boolean isAdmissionRejection(A2AError error) {
        Integer code = error.getCode();
        return code != null && code == A2AErrorCodes.INTERNAL.code() && error.getDetails() != null
                && error.getDetails().containsKey("businessCode");
    }

    /**
     * Applies a bounded random jitter of ±20% to the backoff delay so that
     * multiple runtime instances rejected by the same admission gate do not
     * retry in lockstep (thundering herd).
     *
     * @param baseDelayMs the exponential backoff base delay
     * @return the jittered delay in milliseconds
     */
    private static long withRetryJitter(long baseDelayMs) {
        double factor = 1.0 + ThreadLocalRandom.current().nextDouble(-RETRY_JITTER_RATIO, RETRY_JITTER_RATIO);
        return Math.max(0L, BigDecimal.valueOf(baseDelayMs).multiply(BigDecimal.valueOf(factor))
                .setScale(0, RoundingMode.HALF_UP).longValue());
    }

    private Optional<Task> awaitInputRequired(String taskId) {
        Instant deadline = Instant.now().plus(INPUT_REQUIRED_WAIT);
        while (!isStopped && Instant.now().isBefore(deadline)) {
            Task task = taskStore.get(taskId);
            if (task != null && task.status() != null) {
                if (task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED) {
                    return Optional.of(task);
                }
                if (task.status().state().isFinal()) {
                    return Optional.empty();
                }
            }
            LockSupport.parkNanos(Duration.ofMillis(INPUT_REQUIRED_POLL_MS).toNanos());
            if (Thread.currentThread().isInterrupted()) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Builds the retry scheduler worker threads: named daemons with a logging
     * uncaught-exception handler. Extends Spring's customizable factory so
     * thread creation stays managed by the pool's factory API.
     */
    private static final class RetryThreadFactory extends CustomizableThreadFactory {
        RetryThreadFactory() {
            super("a2a-continuation-retry-");
            setDaemon(true);
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = super.newThread(runnable);
            thread.setUncaughtExceptionHandler((t, ex) -> log
                    .warn("Uncaught exception on continuation retry scheduler thread={}", t.getName(), ex));
            return thread;
        }
    }
}
