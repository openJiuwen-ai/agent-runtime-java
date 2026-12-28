/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

import com.openjiuwen.service.app.concurrency.PollTicket;
import com.openjiuwen.service.app.concurrency.TaskAdmissionHandoff;
import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.client.DefaultRemoteProjection;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionContext;
import com.openjiuwen.service.app.controller.a2a.client.RemoteProjectionHook;
import com.openjiuwen.service.app.controller.a2a.client.RemoteTaskResultHook;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncDelegationReceipt;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncMemberSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncParentGate;
import com.openjiuwen.service.app.orchestrator.RemoteAsyncDelegationSink.AsyncRoundSnapshot;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.Member;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationBatch.MemberState;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationCoordinatorState.Dispatch;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationCoordinatorState.InvocationCompletion;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationCoordinatorState.PendingInvocation;
import com.openjiuwen.service.app.orchestrator.RemoteInvocationCoordinatorState.Submission;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.server.tasks.TaskStore;
import org.a2aproject.sdk.server.tasks.TaskStoreException;
import org.a2aproject.sdk.spec.A2AError;
import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.ListTasksParams;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.Part;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.IntStream;

/**
 * Runtime-owned fan-out/fan-in coordinator for remote-agent tool-call batches.
 *
 * <p>The dispatcher is shared by all batches in this coordinator instance. It
 * starts remote calls only when a concurrency slot is available and never owns
 * a thread pool; completion callbacks release slots and advance the FIFO.
 * {@code maxConcurrency} bounds only the number of remote call attempts that
 * execute concurrently in this Runtime process (the dispatcher running limit).
 * Once an async delegation receives a pending outcome, the local attempt slot is
 * released and the remote task may keep running; pending remote tasks are not
 * counted against {@code maxConcurrency}, consistent with the HTTP callback
 * delegation mode. No upper bound is enforced on the total number of remote
 * tasks still running after a pending outcome.</p>
 *
 * <p>Recovery reliability is out of scope for iteration 1: process restarts,
 * coordinator rebuilds, cross-instance correlation lookup, and compound-failure
 * retries of an in-flight advance are not guaranteed. Durable state relies on
 * the persisted batch shadow in the shared task store plus the in-memory
 * correlation index and resume claims owned by this coordinator instance.</p>
 *
 * @since 0.1.0
 */
final class RemoteInvocationBatchCoordinator {
    static final String CORRELATION_METADATA_KEY = "runtime.a2a.correlationId";

    static final String PREVIOUS_CORRELATION_METADATA_KEY = "runtime.a2a.previousCorrelationId";

    static final String PRE_CLAIMED_METADATA_KEY = "runtime.a2a.preClaimed";

    static final String ROUND_TOKEN_METADATA_KEY = "runtime.a2a.executionRoundId";

    private static final Logger log = LoggerFactory.getLogger(RemoteInvocationBatchCoordinator.class);

    private static final String SHADOW_PREFIX = "shadow:";

    private static final String REMOTE_BATCH = "_remote_batch";

    private static final String READY_TO_RESUME = "READY_TO_RESUME";

    private static final int CORRELATION_SCAN_BATCH = 8;

    private static final int PENDING_ADVANCE_CAPACITY = 256;

    private static final int PENDING_SCAN_BATCH = 8;

    private static final long PENDING_BACKOFF_BASE_MS = 100L;

    private static final long PENDING_BACKOFF_MAX_MS = 2_000L;

    private static final int SHADOW_LOCK_STRIPES = 64;

    private static final int PER_CORRELATION_LOCK_STRIPES = 64;

    private static final int PER_PARENT_LOCK_STRIPES = 64;

    private static final long ASYNC_TIMEOUT_DISABLED = -1L;

    private static final long DEADLINE_RETRY_INITIAL_DELAY_MS = 100L;

    private static final long DEADLINE_RETRY_MAX_DELAY_MS = 5_000L;

    private static final long INPUT_NOTIFICATION_WAIT_TIMEOUT_MS = 5_000L;
    private static final long INPUT_NOTIFICATION_RETRY_INITIAL_MS = 100L;

    private static final long INPUT_NOTIFICATION_RETRY_MAX_MS = 5_000L;

    private static final long CLOSED_CORRELATION_TTL_MS = 600_000L;

    private static final int CLOSED_CORRELATION_MAX_ENTRIES = 4_096;

    private static final String ASYNC_MARKER_METADATA_KEY = "runtime.a2a.async";

    private static final String ASYNC_IDEMPOTENCY_KEY_METADATA_KEY = "runtime.a2a.idempotencyKey";

    private static final String ASYNC_PARENT_INVOCATION_METADATA_KEY = "runtime.a2a.parentInvocationId";

    private static final String ASYNC_CHILD_INVOCATION_METADATA_KEY = "runtime.a2a.childInvocationId";

    private static final String INVOCATION_ID_METADATA_KEY = "runtime.a2a.invocationId";

    private static final String PARENT_TASK_ID = "runtime.parentTaskId";

    private static final String REMOTE_TOOL_INPUTS = "runtime.remoteToolInputs";

    private static final String REMOTE_BATCH_ID = "runtime.remoteBatchId";

    private static final Set<String> RESERVED_METADATA = Set.of("_interrupt", PARENT_TASK_ID, REMOTE_TOOL_INPUTS,
            REMOTE_BATCH_ID, "runtime.remoteToolResults", ASYNC_MARKER_METADATA_KEY, CORRELATION_METADATA_KEY,
            ASYNC_IDEMPOTENCY_KEY_METADATA_KEY, ASYNC_PARENT_INVOCATION_METADATA_KEY,
            ASYNC_CHILD_INVOCATION_METADATA_KEY, INVOCATION_ID_METADATA_KEY, PRE_CLAIMED_METADATA_KEY,
            ROUND_TOKEN_METADATA_KEY, PREVIOUS_CORRELATION_METADATA_KEY,
            RemoteInvocationBatchMapper.DEADLINE_METADATA_KEY);

    private static final QueryStreamObserver NOOP_OBSERVER = new QueryStreamObserver() {
        @Override
        public void onNext(QueryChunk chunk) {
        }

        @Override
        public void onComplete() {
        }

        @Override
        public void onError(Throwable error) {
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    private final List<Object> shadowLocks = IntStream.range(0, SHADOW_LOCK_STRIPES)
            .mapToObj(index -> new Object()).toList();

    private final List<ReentrantLock> perCorrelationLocks = IntStream.range(0, PER_CORRELATION_LOCK_STRIPES)
            .mapToObj(index -> new ReentrantLock()).toList();

    private final List<ParentGateStripe> perParentStripes = IntStream.range(0, PER_PARENT_LOCK_STRIPES)
            .mapToObj(index -> new ParentGateStripe()).toList();

    private final ConcurrentHashMap<String, CorrelationBinding> correlationIndex = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Long> scheduledDeadlines = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, DeadlineRetry> deadlineRetries = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Long> closedCorrelations = new ConcurrentHashMap<>();

    private final Set<String> resetParents = ConcurrentHashMap.newKeySet();

    private final List<RemoteAsyncDelegationSink.AsyncClosedListener> closedListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private volatile boolean isAsyncDelegationEnabled;

    private volatile long executionNoticeTimeoutMs = ASYNC_TIMEOUT_DISABLED;

    private volatile long resultTimeoutMs = ASYNC_TIMEOUT_DISABLED;

    private volatile LongSupplier deadlineClock = System::currentTimeMillis;

    private final ConcurrentHashMap<String, ScheduledFuture<?>> inputNotificationRetries =
            new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Integer> inputNotificationRetryAttempts =
            new ConcurrentHashMap<>();

    private final TaskStore taskStore;

    private final RemoteAgentCaller client;

    private final String agentId;

    private final Duration queueTimeout;

    private final RemoteInvocationBatchMapper batchMapper;

    private final RemoteProjectionHook projectionHook;

    private final RemoteInvocationCoordinatorState state;

    private final Consumer<ServeRequest> continuation;

    private volatile ContinuationDispatcher ticketContinuation;

    private volatile TaskAdmissionHandoff admissionHandoff;

    private final Object pendingAdvanceLock = new Object();

    private final LinkedHashMap<String, PendingAdvanceEntry> pendingAdvance =
            new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PendingAdvanceEntry> eldest) {
                    return size() > PENDING_ADVANCE_CAPACITY;
                }
            };

    private final Object correlationScanLock = new Object();

    private Iterator<String> correlationScanIterator = Collections.emptyIterator();

    private final BiPredicate<Task, Message> inputNotifier;

    private final RemoteInvocationDispatcher dispatcher;

    private final ScheduledExecutorService scheduler;

    private final ConcurrentHashMap<PendingInvocation, ScheduledFuture<?>> queuedExpiryFutures =
            new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, ScheduledFuture<?>> deadlineFutures = new ConcurrentHashMap<>();

    private final AtomicBoolean isClosed = new AtomicBoolean();

    private final ConcurrentHashMap<String, ParentInputNotificationQueue> pendingInputNotifications =
            new ConcurrentHashMap<>();

    /**
     * Creates a coordinator with a global bounded dispatcher.
     *
     * @param taskStore existing A2A task store
     * @param client remote agent caller SPI
     * @param agentId local agent identity used in shadow keys
     * @param maxConcurrency maximum remote call attempts running concurrently in this Runtime process;
     *        does not limit the number of remote tasks still pending after an async outcome
     * @param maxQueueSize maximum queued remote members
     * @param queueTimeoutSeconds maximum queue wait in seconds
     * @param continuation parent request continuation
     * @param projectionHook optional presentation projection
     * @param taskResultHook optional successful Task result extractor
     */
    RemoteInvocationBatchCoordinator(TaskStore taskStore, RemoteAgentCaller client, String agentId, int maxConcurrency,
            int maxQueueSize, long queueTimeoutSeconds, Consumer<ServeRequest> continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook) {
        this(taskStore, client, agentId, maxConcurrency, maxQueueSize, queueTimeoutSeconds, continuation,
                projectionHook, taskResultHook, null);
    }

    /**
     * Creates a coordinator with a global bounded dispatcher and an optional input-required notifier.
     *
     * @param taskStore existing A2A task store
     * @param client remote agent caller SPI
     * @param agentId local agent identity used in shadow keys
     * @param maxConcurrency maximum remote call attempts running concurrently in this Runtime process;
     *        does not limit the number of remote tasks still pending after an async outcome
     * @param maxQueueSize maximum queued remote members
     * @param queueTimeoutSeconds maximum queue wait in seconds
     * @param continuation parent request continuation
     * @param projectionHook optional presentation projection
     * @param taskResultHook optional successful Task result extractor
     * @param inputNotifier optional parent input-required event notifier returning whether the
     *        status update was persisted; null disables publication
     */
    RemoteInvocationBatchCoordinator(TaskStore taskStore, RemoteAgentCaller client, String agentId, int maxConcurrency,
            int maxQueueSize, long queueTimeoutSeconds, Consumer<ServeRequest> continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook,
            BiPredicate<Task, Message> inputNotifier) {
        this(taskStore, client, agentId == null || agentId.isBlank() ? "agent" : agentId,
                createDispatcher(maxConcurrency, maxQueueSize, queueTimeoutSeconds), continuation,
                projectionHook, taskResultHook, inputNotifier);
    }

    RemoteInvocationBatchCoordinator(TaskStore taskStore, RemoteAgentCaller client, String agentId,
            RemoteInvocationDispatcher dispatcher, Consumer<ServeRequest> continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook) {
        this(taskStore, client, agentId, dispatcher, continuation, projectionHook, taskResultHook, null);
    }

    RemoteInvocationBatchCoordinator(TaskStore taskStore, RemoteAgentCaller client, String agentId,
            RemoteInvocationDispatcher dispatcher, Consumer<ServeRequest> continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook,
            BiPredicate<Task, Message> inputNotifier) {
        this.taskStore = taskStore;
        this.client = client;
        this.agentId = agentId;
        this.queueTimeout = dispatcher.queueTimeout();
        this.dispatcher = dispatcher;
        this.state = new RemoteInvocationCoordinatorState(dispatcher);
        this.continuation = continuation;
        this.ticketContinuation = continuation == null
                ? (request, ticket) -> { }
                : (request, ticket) -> continuation.accept(request);
        this.projectionHook = projectionHook == null ? new DefaultRemoteProjection() : projectionHook;
        this.batchMapper = new RemoteInvocationBatchMapper(taskResultHook);
        this.inputNotifier = inputNotifier;
        this.scheduler = createScheduler();
    }

    private static ScheduledExecutorService createScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("remote-invocation-batch-scheduler");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((source, error) ->
                    log.error("Uncaught remote invocation batch scheduler error thread={}", source.getName(), error));
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }

    /**
     * Releases coordinator-owned scheduler resources and cancels pending expiry tasks.
     */
    void close() {
        if (!isClosed.compareAndSet(false, true)) {
            return;
        }
        for (PendingInvocation invocation : new ArrayList<>(queuedExpiryFutures.keySet())) {
            cancelQueuedExpiry(invocation);
        }
        for (String key : new ArrayList<>(deadlineFutures.keySet())) {
            cancelDeadlineFuture(key);
        }
        for (String parentTaskId : new ArrayList<>(inputNotificationRetries.keySet())) {
            cancelInputNotificationRetry(parentTaskId);
        }
        scheduler.shutdownNow();
    }

    private static RemoteInvocationDispatcher createDispatcher(int maxConcurrency, int maxQueueSize,
            long queueTimeoutSeconds) {
        if (maxConcurrency <= 0) {
            throw new IllegalArgumentException("maxConcurrency must be greater than zero");
        }
        if (maxQueueSize < 0) {
            throw new IllegalArgumentException("maxQueueSize must not be negative");
        }
        if (queueTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("queueTimeoutSeconds must be greater than zero");
        }
        return new RemoteInvocationDispatcher(maxConcurrency, maxQueueSize, Duration.ofSeconds(queueTimeoutSeconds));
    }

    void stopDispatching() {
        logExpiredInvocations(dispatcher.stopOwner(this));
        correlationIndex.clear();
        clearAllPendingInputNotifications();
    }

    /**
     * Executes a normalized Core interrupt batch.
     *
     * @param interrupt normalized single or multi-member interrupt
     * @param request current parent request
     * @param observer parent observer for remote business output
     * @return asynchronous batch resolution
     */
    CompletableFuture<BatchResolution> execute(Map<String, Object> interrupt, ServeRequest request,
            QueryStreamObserver observer) {
        String parentTaskId = parentTaskId(request);
        RemoteInvocationBatch batch;
        try {
            batch = batchMapper.parse(interrupt, request, parentTaskId, new SerialQueryStreamObserver(observer));
        } catch (IllegalArgumentException ex) {
            return CompletableFuture.failedFuture(ex);
        }
        Optional<CompletableFuture<BatchResolution>> conflict = registerBatch(batch);
        if (conflict.isPresent()) {
            return conflict.get();
        }
        if (isAsyncDelegationEnabled && isControlledA2AContext(request)) {
            Optional<CompletableFuture<BatchResolution>> asyncConflict = prepareAsyncBatch(batch);
            if (asyncConflict.isPresent()) {
                return asyncConflict.get();
            }
        }
        for (Member member : batch.members) {
            submit(new PendingInvocation(batch, member, this));
        }
        return batch.completion;
    }

    private Optional<CompletableFuture<BatchResolution>> registerBatch(RemoteInvocationBatch batch) {
        String parentTaskId = batch.parentTaskId;
        if (state.hasActiveBatch(parentTaskId)) {
            return Optional.of(CompletableFuture
                    .failedFuture(new IllegalStateException("REMOTE_BATCH_ALREADY_ACTIVE: " + parentTaskId)));
        }
        Task persisted = taskStore.get(shadowTaskId(parentTaskId));
        if (isBatchShadow(persisted)) {
            return Optional.of(CompletableFuture
                    .failedFuture(new IllegalStateException("REMOTE_BATCH_ALREADY_PENDING: " + parentTaskId)));
        }
        if (!state.registerBatch(batch)) {
            return Optional.of(CompletableFuture
                    .failedFuture(new IllegalStateException("REMOTE_BATCH_ALREADY_ACTIVE: " + parentTaskId)));
        }
        return Optional.empty();
    }

    private Optional<CompletableFuture<BatchResolution>> prepareAsyncBatch(RemoteInvocationBatch batch) {
        List<String> createdCorrelations = new ArrayList<>();
        for (Member member : batch.members) {
            member.deadlineMillisEpoch = 0L;
            member.waitPhase = RemoteInvocationBatch.WaitPhase.NONE;
            member.resultRemainingMillis = -1L;
            member.isExecutionNoticeReceived = false;
            member.isSubmissionAccepted = false;
            member.inputRequiredState = "";
            String correlationId = member.correlationId == null || member.correlationId.isBlank()
                    ? UUID.randomUUID().toString() : member.correlationId;
            if (correlationIndex.putIfAbsent(correlationId,
                    new CorrelationBinding(correlationId, batch.parentTaskId, batch.batchId,
                            member.toolCallId)) != null) {
                createdCorrelations.forEach(correlationIndex::remove);
                state.removeBatch(batch);
                return Optional.of(CompletableFuture.failedFuture(
                        new IllegalStateException("REMOTE_BATCH_CORRELATION_CONFLICT: " + correlationId)));
            }
            createdCorrelations.add(correlationId);
            member.correlationId = correlationId;
            if (member.invocationId == null || member.invocationId.isBlank()) {
                member.invocationId = UUID.randomUUID().toString();
            }
            if (member.childInvocationId == null || member.childInvocationId.isBlank()) {
                member.childInvocationId = UUID.randomUUID().toString();
            }
        }
        batch.isAsyncDelegation = true;
        String requestedRoundToken = batch.request.getMetadata() == null ? ""
                : stringValue(batch.request.getMetadata().get(ROUND_TOKEN_METADATA_KEY));
        String roundToken = requestedRoundToken.isBlank() ? UUID.randomUUID().toString() : requestedRoundToken;
        batch.executionRoundId = roundToken;
        batch.isRoundExited = false;
        batch.isResultReady = false;
        batch.isWaitingPersisted = false;
        try {
            saveShadow(batch, RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE);
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            createdCorrelations.forEach(correlationIndex::remove);
            state.removeBatch(batch);
            return Optional.of(CompletableFuture.failedFuture(ex));
        }
        return Optional.empty();
    }

    private static boolean isControlledA2AContext(ServeRequest request) {
        return request != null && request.getMetadata() != null
                && !stringValue(request.getMetadata().get(PARENT_TASK_ID)).isBlank();
    }

    /**
     * Resumes selected members of an existing remote batch shadow.
     *
     * @param request current parent request containing trusted targeted inputs
     * @param observer parent observer for remote business output
     * @return empty when no remote batch shadow exists
     */
    Optional<CompletableFuture<BatchResolution>> resume(ServeRequest request, QueryStreamObserver observer) {
        if (isRemoteToolResultRequest(request)) {
            return Optional.empty();
        }
        String parentTaskId = parentTaskId(request);
        String shadowId = shadowTaskId(parentTaskId);
        Map<String, String> targetedInputs = targetedInputs(request);
        Optional<Map<?, ?>> located = readBatchSnapshot(shadowId);
        if (located.isEmpty()) {
            return missingBatch(targetedInputs);
        }
        List<String> closedCorrelationIds = new ArrayList<>();
        ResumeStep step;
        try {
            synchronized (shadowLock(shadowId)) {
                step = prepareResumeStep(request, targetedInputs, located.get(), observer, closedCorrelationIds);
            }
        } finally {
            notifyClosedCorrelations(closedCorrelationIds);
        }
        if (step.batch().isEmpty()) {
            return step.immediate();
        }
        RemoteInvocationBatch batch = step.batch().get();
        batch.resumedMembers.values().forEach(member -> submit(new PendingInvocation(batch, member, this)));
        return Optional.of(batch.completion);
    }

    private ResumeStep prepareResumeStep(ServeRequest request, Map<String, String> targetedInputs, Map<?, ?> located,
            QueryStreamObserver observer, List<String> closedCorrelationIds) {
        String parentTaskId = parentTaskId(request);
        String shadowId = shadowTaskId(parentTaskId);
        Optional<Map<?, ?>> latest = readBatchSnapshot(shadowId);
        if (latest.isEmpty()) {
            return new ResumeStep(missingBatch(targetedInputs), Optional.empty());
        }
        Map<?, ?> snapshot = latest.get();
        String batchId = stringValue(snapshot.get("batchId"));
        String snapshotParentId = stringValue(snapshot.get("parentTaskId"));
        if ((!snapshotParentId.isBlank() && !snapshotParentId.equals(parentTaskId))
                || !batchId.equals(stringValue(located.get("batchId")))) {
            return new ResumeStep(rejectResume("REMOTE_BATCH_PARENT_MISMATCH"), Optional.empty());
        }
        boolean isAsyncBatchSnapshot = isAsyncSnapshot(snapshot);
        if (isAsyncBatchSnapshot && !isControlledA2AContext(request)) {
            return new ResumeStep(Optional.empty(), Optional.empty());
        }
        if (isAsyncBatchSnapshot) {
            Optional<CompletableFuture<BatchResolution>> mismatch = validateAsyncSnapshot(snapshot, request,
                    parentTaskId, batchId);
            if (mismatch.isPresent()) {
                return new ResumeStep(mismatch, Optional.empty());
            }
        }
        RemoteInvocationBatch batch = batchMapper.restore(snapshot, request, parentTaskId,
                new SerialQueryStreamObserver(observer));
        boolean isReady = isReadySnapshot(snapshot)
                || (isResumingSnapshot(snapshot) && hasValidResumeClaim(parentTaskId, batchId));
        if (isReady) {
            return new ResumeStep(checkAndResumeReady(batch, parentTaskId, targetedInputs), Optional.empty());
        }
        Optional<CompletableFuture<BatchResolution>> rejected = prepareWaitingBatch(batch, targetedInputs,
                parentTaskId, request.lastUserQuery(), closedCorrelationIds);
        return new ResumeStep(rejected, rejected.isPresent() ? Optional.empty() : Optional.of(batch));
    }

    private record ResumeStep(Optional<CompletableFuture<BatchResolution>> immediate,
            Optional<RemoteInvocationBatch> batch) {
    }

    private static boolean isRemoteToolResultRequest(ServeRequest request) {
        return request.getMetadata().get("runtime.remoteToolResults") instanceof Map<?, ?>
                && !stringValue(request.getMetadata().get(REMOTE_BATCH_ID)).isBlank();
    }

    private Optional<CompletableFuture<BatchResolution>> validateAsyncSnapshot(Map<?, ?> snapshot,
            ServeRequest request, String parentTaskId, String batchId) {
        String requestedRoundToken = stringValue(request.getMetadata().get(ROUND_TOKEN_METADATA_KEY));
        String snapshotRoundToken = stringValue(snapshot.get("executionRoundId"));
        if (!requestedRoundToken.isBlank() && !requestedRoundToken.equals(snapshotRoundToken)) {
            return rejectResume("REMOTE_BATCH_PARENT_MISMATCH");
        }
        if (READY_TO_RESUME.equals(stringValue(snapshot.get("state")))
                && !RemoteAsyncDelegationSink.parentTaskMatchesBatch(taskStore.get(parentTaskId), batchId)) {
            return rejectResume("REMOTE_BATCH_PARENT_MISMATCH");
        }
        return Optional.empty();
    }

    private Optional<CompletableFuture<BatchResolution>> checkAndResumeReady(RemoteInvocationBatch batch,
            String parentTaskId, Map<String, String> targetedInputs) {
        if (state.isResumingBatch(parentTaskId, batch.batchId) && !hasValidResumeClaim(parentTaskId, batch.batchId)) {
            return rejectActiveBatch(parentTaskId);
        }
        return resumeReadyBatch(batch, targetedInputs);
    }

    private Optional<Map<?, ?>> readBatchSnapshot(String shadowId) {
        Task shadow = taskStore.get(shadowId);
        if (shadow != null && shadow.metadata() != null
                && shadow.metadata().get(REMOTE_BATCH) instanceof Map<?, ?> raw) {
            return Optional.of(raw);
        }
        return Optional.empty();
    }

    private static boolean isReadySnapshot(Map<?, ?> snapshot) {
        return READY_TO_RESUME.equals(stringValue(snapshot.get("state")));
    }

    private static Optional<CompletableFuture<BatchResolution>> missingBatch(Map<String, String> targetedInputs) {
        return targetedInputs.isEmpty() ? Optional.empty() : rejectResume("REMOTE_BATCH_PARENT_MISMATCH");
    }

    private static Optional<CompletableFuture<BatchResolution>> rejectResume(String code) {
        return Optional.of(CompletableFuture.failedFuture(new IllegalArgumentException(code)));
    }

    private static Optional<CompletableFuture<BatchResolution>> rejectActiveBatch(String parentTaskId) {
        return Optional.of(CompletableFuture
                .failedFuture(new IllegalStateException("REMOTE_BATCH_ALREADY_ACTIVE: " + parentTaskId)));
    }

    boolean recoverCallback(Task task) {
        if (task == null || task.id() == null || task.id().isBlank()) {
            return false;
        }
        if (recoverPersistedCallback(task)) {
            return true;
        }
        state.rememberEarlyCallback(task);
        // Initial publication may have finished after the first lookup but before enqueueing.
        if (!recoverPersistedCallback(task)) {
            return false;
        }
        state.forgetEarlyCallback(task);
        return true;
    }

    private boolean recoverPersistedCallback(Task task) {
        var shadows = taskStore.list(ListTasksParams.builder().build()).tasks();
        for (Task shadow : shadows) {
            if (!isBatchShadow(shadow)) {
                continue;
            }
            Map<?, ?> rawBatch = (Map<?, ?>) shadow.metadata().get(REMOTE_BATCH);
            if (isAsyncSnapshot(rawBatch)) {
                continue;
            }
            if (containsRemoteTask(rawBatch, task.id()) && recoverShadow(shadow.id(), task)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsRemoteTask(Map<?, ?> rawBatch, String taskId) {
        return rawBatch.get("members") instanceof List<?> members && members.stream().anyMatch(member ->
                member instanceof Map<?, ?> rawMember && taskId.equals(stringValue(rawMember.get("remoteTaskId"))));
    }

    private boolean recoverShadow(String shadowId, Task task) {
        Optional<ServeRequest> resumeRequest;
        synchronized (shadowLock(shadowId)) {
            // The list result only locates the shadow. Another callback may already have updated it.
            Task shadow = taskStore.get(shadowId);
            if (!isBatchShadow(shadow)) {
                return false;
            }
            Map<?, ?> rawBatch = (Map<?, ?>) shadow.metadata().get(REMOTE_BATCH);
            if (isAsyncSnapshot(rawBatch)) {
                return false;
            }
            RemoteInvocationBatch batch = restoreCallbackBatch(shadow, rawBatch);
            Optional<Member> matched = batch.members.stream().filter(member -> task.id().equals(member.remoteTaskId))
                    .findFirst();
            if (matched.isEmpty()) {
                return false;
            }
            Member member = matched.get();
            if (member.state == MemberState.COMPLETED || isReadySnapshot(rawBatch)) {
                return true;
            }
            resumeRequest = saveCallbackOutcome(batch, member, task);
        }
        resumeRequest.ifPresent(continuation);
        return true;
    }

    private RemoteInvocationBatch restoreCallbackBatch(Task shadow, Map<?, ?> rawBatch) {
        String parentTaskId = stringValue(rawBatch.get("parentTaskId"));
        ServeRequest request = new ServeRequest();
        request.setConversationId(shadow.contextId());
        request.setMetadata(parentTaskId.isBlank() ? Map.of() : Map.of(PARENT_TASK_ID, parentTaskId));
        request = batchMapper.continuationRequest(rawBatch, request);
        Map<String, Object> requestMetadata = new LinkedHashMap<>(request.getMetadata());
        requestMetadata.put(PARENT_TASK_ID, parentTaskId);
        requestMetadata.put(REMOTE_BATCH_ID, stringValue(rawBatch.get("batchId")));
        request.setMetadata(requestMetadata);
        return batchMapper.restore(rawBatch, request, parentTaskId, new SerialQueryStreamObserver(NOOP_OBSERVER));
    }

    private Optional<ServeRequest> saveCallbackOutcome(RemoteInvocationBatch batch, Member member, Task task) {
        try {
            batchMapper.applyOutcome(member, batchMapper.callbackOutcome(task), null);
        } catch (A2aPartContent.ResultHookException error) {
            batchMapper.applyOutcome(member, null, error);
        }
        String shadowState = batchMapper.shadowState(batch);
        saveShadow(batch, shadowState);
        return READY_TO_RESUME.equals(shadowState)
                && !state.isResumingBatch(batch.parentTaskId, batch.batchId)
                ? Optional.of(batch.request) : Optional.empty();
    }

    private Optional<CompletableFuture<BatchResolution>> resumeReadyBatch(RemoteInvocationBatch batch,
            Map<String, String> targetedInputs) {
        Set<String> memberIds = new LinkedHashSet<>();
        batch.members.forEach(member -> memberIds.add(member.toolCallId));
        for (String toolCallId : targetedInputs.keySet()) {
            if (!memberIds.contains(toolCallId)) {
                return Optional.of(CompletableFuture
                        .failedFuture(new IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_UNKNOWN: " + toolCallId)));
            }
        }
        return Optional.of(CompletableFuture.completedFuture(batchMapper.resolution(batch)));
    }

    private Optional<CompletableFuture<BatchResolution>> prepareWaitingBatch(RemoteInvocationBatch batch,
            Map<String, String> targetedInputs, String parentTaskId, String lastUserQuery,
            List<String> closedCorrelationIds) {
        List<Member> pending = batch.members.stream().filter(member -> member.state == MemberState.INPUT_REQUIRED)
                .toList();
        Map<String, String> effectiveInputs;
        if (targetedInputs.isEmpty()) {
            if (pending.size() != 1) {
                return Optional.of(CompletableFuture
                        .failedFuture(new IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_REQUIRED")));
            }
            effectiveInputs = Map.of(pending.get(0).toolCallId, lastUserQuery);
        } else {
            effectiveInputs = targetedInputs;
        }
        Map<String, Member> membersById = new LinkedHashMap<>();
        batch.members.forEach(member -> membersById.put(member.toolCallId, member));
        for (String toolCallId : effectiveInputs.keySet()) {
            Member member = membersById.get(toolCallId);
            if (member == null) {
                return Optional.of(CompletableFuture
                        .failedFuture(new IllegalArgumentException("REMOTE_TOOL_INPUT_TARGET_UNKNOWN: " + toolCallId)));
            }
            if (member.state != MemberState.INPUT_REQUIRED) {
                return Optional.of(CompletableFuture
                        .failedFuture(new IllegalArgumentException("REMOTE_TOOL_INPUT_STATE_CONFLICT: " + toolCallId)));
            }
        }
        Map<String, Member> selected = new LinkedHashMap<>();
        effectiveInputs.forEach((toolCallId, input) -> {
            Member member = membersById.get(toolCallId);
            if (batch.isAsyncDelegation) {
                rotateResumedMemberIdentity(batch, member, closedCorrelationIds);
            }
            member.message = input;
            member.resultCategory = null;
            member.inputPrompt = null;
            member.state = MemberState.QUEUED;
            member.queuedAt = Instant.now();
            selected.put(toolCallId, member);
        });
        batch.resumedMembers = selected;
        if (!state.registerBatch(batch)) {
            return rejectActiveBatch(parentTaskId);
        }
        if (batch.isAsyncDelegation) {
            batch.isResultReady = isResultReady(batch);
            saveShadow(batch, asyncShadowState(batch));
        }
        return Optional.empty();
    }

    private void rotateResumedMemberIdentity(RemoteInvocationBatch batch, Member member,
            List<String> closedCorrelationIds) {
        String oldCorrelation = member.correlationId;
        if (oldCorrelation != null && !oldCorrelation.isBlank()) {
            correlationIndex.remove(oldCorrelation);
            markClosedCorrelationLocked(oldCorrelation);
            closedCorrelationIds.add(oldCorrelation);
            member.previousCorrelationId = oldCorrelation;
        }
        String newCorrelation = UUID.randomUUID().toString();
        correlationIndex.put(newCorrelation,
                new CorrelationBinding(newCorrelation, batch.parentTaskId, batch.batchId, member.toolCallId));
        member.correlationId = newCorrelation;
        member.invocationId = UUID.randomUUID().toString();
        member.childInvocationId = UUID.randomUUID().toString();
        member.deadlineMillisEpoch = 0L;
        member.isCurrentInvocationAccepted = false;
        member.isSubmissionAccepted = false;
    }

    private static boolean isBatchShadow(Task task) {
        return task != null && task.status() != null && task.status().state() == TaskState.TASK_STATE_INPUT_REQUIRED
                && task.metadata() != null && task.metadata().get(REMOTE_BATCH) instanceof Map<?, ?>;
    }

    private void submit(PendingInvocation invocation) {
        Submission submission = state.submit(invocation);
        if (submission == Submission.IGNORED) {
            return;
        }
        logMemberState(invocation.batch(), invocation.member());
        if (submission == Submission.START) {
            start(invocation);
            return;
        }
        if (submission == Submission.QUEUED) {
            scheduleQueuedExpiry(invocation);
            return;
        }
        if (submission == Submission.OVERLOADED) {
            finishBatchIfSettled(invocation.batch());
        }
    }

    private void scheduleQueuedExpiry(PendingInvocation invocation) {
        ScheduledFuture<?> future;
        try {
            future = scheduler.schedule(() -> expireQueued(invocation), queueTimeout.toMillis(),
                    TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ex) {
            log.warn("Queued invocation expiry scheduling rejected; expiring invocation immediately "
                    + "parentTaskId={} batchId={} toolCallId={}", invocation.batch().parentTaskId,
                    invocation.batch().batchId, invocation.member().toolCallId, ex);
            expireQueued(invocation);
            return;
        }
        ScheduledFuture<?> previous = queuedExpiryFutures.put(invocation, future);
        if (previous != null) {
            previous.cancel(false);
        }
        if (isClosed.get() && queuedExpiryFutures.remove(invocation, future)) {
            future.cancel(false);
        }
    }

    private void cancelQueuedExpiry(PendingInvocation invocation) {
        ScheduledFuture<?> future = queuedExpiryFutures.remove(invocation);
        if (future != null) {
            future.cancel(false);
        }
    }

    private void cancelQueuedExpiriesForParent(String parentTaskId) {
        for (PendingInvocation invocation : new ArrayList<>(queuedExpiryFutures.keySet())) {
            if (parentTaskId.equals(invocation.batch().parentTaskId)) {
                cancelQueuedExpiry(invocation);
            }
        }
    }

    private void cancelQueuedExpiriesForBatch(RemoteInvocationBatch batch) {
        for (PendingInvocation invocation : new ArrayList<>(queuedExpiryFutures.keySet())) {
            if (invocation.batch() == batch) {
                cancelQueuedExpiry(invocation);
            }
        }
    }

    private void expireQueued(PendingInvocation invocation) {
        cancelQueuedExpiry(invocation);
        if (!state.expireQueued(invocation)) {
            return;
        }
        logMemberState(invocation.batch(), invocation.member());
        finishBatchIfSettled(invocation.batch());
    }

    private void start(PendingInvocation invocation) {
        if (invocation.owner() != this) {
            invocation.owner().start(invocation);
            return;
        }
        cancelQueuedExpiry(invocation);
        RemoteInvocationBatch batch = invocation.batch();
        if (!state.prepareStart(invocation)) {
            startNextQueuedAfterReleasedSlot();
            finishBatchIfSettled(batch);
            return;
        }
        Member member = invocation.member();
        Map<String, Object> metadata = outboundMetadata(batch.request.getMetadata());
        if (batch.isAsyncDelegation && batch.resumedMembers.containsKey(member.toolCallId)) {
            mergeAsyncOutboundMetadata(metadata, member.requestMetadata);
        } else {
            metadata.putAll(member.requestMetadata);
        }
        // Also filter member metadata and restored batches: remote model selection is not supported.
        metadata.remove("model_name");

        // The inbound target declaration (v0830 params.metadata.agentId) names the
        // current agent and must not leak into outbound calls: the downstream target
        // is member.agentName, and a stale declared agentId fails the gateway
        // path-entry consistency check (G3 VALIDATION_AGENT_ID) on gateway legs.
        metadata.remove("agentId");
        if (batch.isAsyncDelegation && member.correlationId != null && !member.correlationId.isBlank()) {
            metadata.put(CORRELATION_METADATA_KEY, member.correlationId);
        }
        if (batch.isAsyncDelegation) {
            metadata.put(ASYNC_MARKER_METADATA_KEY, true);
            metadata.put(PARENT_TASK_ID, batch.parentTaskId);
            metadata.put(CORRELATION_METADATA_KEY, member.correlationId);
            if (member.previousCorrelationId != null && !member.previousCorrelationId.isBlank()) {
                metadata.put(PREVIOUS_CORRELATION_METADATA_KEY, member.previousCorrelationId);
            }
            metadata.put(ASYNC_IDEMPOTENCY_KEY_METADATA_KEY, asyncIdempotencyKey(batch, member));
            metadata.put(ASYNC_PARENT_INVOCATION_METADATA_KEY, batch.batchId);
            metadata.put(ASYNC_CHILD_INVOCATION_METADATA_KEY, member.childInvocationId);
            metadata.put(INVOCATION_ID_METADATA_KEY, member.invocationId);
        }
        String userId = batch.request.getUserId();
        if (userId != null && !userId.isBlank() && !metadata.containsKey("userId")) {
            metadata.put("userId", userId);
        }
        RemoteCall call = new RemoteCall(member.agentName, member.message, remoteContextId(batch, member),
                optionalNonBlank(member.remoteTaskId).orElse(null), metadata, batch.request.lastUserMessageMetadata(),
                batch.request.isStream(), member.parts);
        CompletableFuture<RemoteCallOutcome> future;
        try {
            future = client.callOutcome(call, new MemberEventObserver(batch, member));
        } catch (RuntimeException ex) {
            // Synchronous caller failures (for example A2AClientException before a Future exists)
            // must release the running slot and settle the member exactly once.
            finishInvocation(invocation, null, ex);
            return;
        }
        future.whenComplete((outcome, error) -> finishInvocation(invocation, outcome, error));
    }

    private void finishInvocation(PendingInvocation invocation, RemoteCallOutcome outcome, Throwable error) {
        cancelQueuedExpiry(invocation);
        RemoteInvocationBatch batch = invocation.batch();
        Member member = invocation.member();
        InvocationCompletion completion = state.finishInvocation(invocation, () -> {
            batchMapper.applyOutcome(member, outcome, error, batch.isAsyncDelegation);
            if (batch.isAsyncDelegation) {
                applyAsyncInvocationOutcome(member, outcome, error);
            }
        });
        if (completion.isOutcomeApplied()) {
            logMemberState(batch, member);
        }
        logExpiredInvocations(completion.expired());
        PendingInvocation next = completion.next();
        if (next != null) {
            if (state.isResolved(next.batch())) {
                start(next);
                finishBatchIfSettled(batch);
                return;
            }
            logMemberState(next.batch(), next.member());
            start(next);
        }
        finishBatchIfSettled(batch);
    }

    private void applyAsyncInvocationOutcome(Member member, RemoteCallOutcome outcome, Throwable error) {
        if (error != null) {
            member.clearWaitState();
            return;
        }
        if (!RemoteInvocationBatchMapper.isPendingOutcome(outcome)) {
            if (outcome != null && !"REMOTE_UNAVAILABLE".equals(outcome.resultCategory())) {
                // Direct terminal/input-required outcomes mean the submission succeeded and the remote answered
                // immediately; only explicit submit-failure outcomes stay outside the accepted set.
                member.isSubmissionAccepted = true;
            }
            member.clearWaitState();
            return;
        }
        member.isSubmissionAccepted = true;
        long now = deadlineClock.getAsLong();
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED) {
            member.waitPhase = RemoteInvocationBatch.WaitPhase.WAITING_RESULT;
            member.isExecutionNoticeReceived = true;
            member.deadlineMillisEpoch = deadlineFor(member.resultRemainingMillis, now);
            member.resultRemainingMillis = -1L;
            return;
        }
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_RESULT
                || member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_EXECUTION_NOTICE
                || member.isExecutionNoticeReceived) {
            return;
        }
        member.waitPhase = RemoteInvocationBatch.WaitPhase.WAITING_EXECUTION_NOTICE;
        member.isExecutionNoticeReceived = false;
        member.deadlineMillisEpoch = deadlineFor(executionNoticeTimeoutMs, now);
        member.resultRemainingMillis = -1L;
    }

    private static long deadlineFor(long timeoutMs, long now) {
        if (timeoutMs < 0L) {
            return 0L;
        }
        if (timeoutMs == 0L) {
            return now > 0L ? now : 1L;
        }
        try {
            return Math.addExact(now, timeoutMs);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private void logExpiredInvocations(List<PendingInvocation> expired) {
        for (PendingInvocation candidate : expired) {
            if (candidate.owner() != this) {
                candidate.owner().logExpiredInvocations(List.of(candidate));
                continue;
            }
            cancelQueuedExpiry(candidate);
            if (state.isResolved(candidate.batch())) {
                continue;
            }
            logMemberState(candidate.batch(), candidate.member());
            finishBatchIfSettled(candidate.batch());
        }
    }

    private void finishBatchIfSettled(RemoteInvocationBatch batch) {
        String shadowId = shadowTaskId(batch.parentTaskId);
        try {
            BatchResolution resolution;
            List<String> closedCorrelationIds = new ArrayList<>();
            synchronized (shadowLock(shadowId)) {
                if (!state.settle(batch)) {
                    return;
                }
                resolution = resolveSettledBatch(batch, shadowId, closedCorrelationIds);
            }
            notifyClosedCorrelations(closedCorrelationIds);
            if (!resolution.isReadyToResume() || resolution.shouldResume()) {
                replayEarlyCallbacks(batch);
            }
            batch.observer.awaitDrained();
            state.removeBatch(batch);
            batch.completion.complete(resolution);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.error("Remote invocation batch settlement failed parentTaskId={} conversationId={} batchId={}",
                    batch.parentTaskId, batch.request.getConversationId(), batch.batchId, ex);
            state.removeBatch(batch);
            batch.completion.completeExceptionally(ex);
        }
    }

    private BatchResolution resolveSettledBatch(RemoteInvocationBatch batch, String shadowId,
            List<String> closedCorrelationIds) {
        if (batch.isAsyncDelegation) {
            if (resetParents.contains(batch.parentTaskId)) {
                deleteShadow(batch.parentTaskId);
                closedCorrelationIds.addAll(removeAsyncBatch(batch.parentTaskId, batch.batchId));
                clearDeadlineState(batch.parentTaskId, batch.batchId);
                return batchMapper.resolution(batch);
            }
            mergeAsyncShadow(batch, shadowId);
            batch.isResultReady = isResultReady(batch);
            BatchResolution resolution = batchMapper.resolution(batch);
            if (!hasAcceptedSubmission(batch)) {
                // D-07: every member failed during submission. Do not persist a waiting state or enter
                // INPUT_REQUIRED; report the member failures directly to the caller.
                deleteShadow(batch.parentTaskId);
                closedCorrelationIds.addAll(removeAsyncBatch(batch.parentTaskId, batch.batchId));
                clearDeadlineState(batch.parentTaskId, batch.batchId);
                return resolution;
            }
            saveShadow(batch, asyncShadowState(batch));
            if (resolution.isReadyToResume()) {
                return batchMapper.earlyWaitingResolution(batch);
            }
            return resolution;
        }
        if (!batch.resumedMembers.isEmpty()) {
            mergeCallbackResults(batch, shadowId);
        }
        BatchResolution resolution = batchMapper.resolution(batch);
        if (!resolution.isReadyToResume() || batch.shouldResume) {
            saveShadow(batch, batchMapper.shadowState(batch));
        } else {
            deleteShadow(batch.parentTaskId);
        }
        return resolution;
    }

    private void mergeAsyncShadow(RemoteInvocationBatch batch, String shadowId) {
        Optional<Map<?, ?>> snapshotOpt = readBatchSnapshot(shadowId)
                .filter(saved -> batch.batchId.equals(stringValue(saved.get("batchId"))));
        if (snapshotOpt.isEmpty()) {
            return;
        }
        RemoteInvocationBatch latest;
        try {
            latest = batchMapper.restore(snapshotOpt.get(), batch.request, batch.parentTaskId, batch.observer);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            log.warn("Async shadow merge restore failed parentTaskId={} batchId={}", batch.parentTaskId,
                    batch.batchId, ex);
            return;
        }
        batch.executionRoundId = latest.executionRoundId;
        batch.isRoundExited = latest.isRoundExited;
        batch.isWaitingPersisted = latest.isWaitingPersisted;
        batch.isInputProjectionPending = latest.isInputProjectionPending;
        batch.isResuming = latest.isResuming;
        batch.isAsyncDelegation = latest.isAsyncDelegation;
        Map<String, Member> savedMembers = new LinkedHashMap<>();
        latest.members.forEach(member -> savedMembers.put(member.toolCallId, member));
        batch.members.replaceAll(local -> mergeAsyncMember(local, savedMembers.get(local.toolCallId)));
    }

    private static Member mergeAsyncMember(Member local, Member saved) {
        if (saved == null) {
            return local;
        }
        if (hasText(local.correlationId) && hasText(saved.correlationId)
                && !local.correlationId.equals(saved.correlationId)) {
            return local;
        }
        int localRank = memberStateRank(local.state);
        int savedRank = memberStateRank(saved.state);
        if (savedRank > localRank) {
            return saved;
        }
        if (localRank > savedRank) {
            return local;
        }
        if (localRank == 3) {
            boolean isSameState = local.state == saved.state;
            boolean isSameResult = java.util.Objects.equals(local.result, saved.result);
            boolean hasSavedResult = saved.result != null
                    && (!(saved.result instanceof String text) || !text.isBlank());
            // A persisted COMPLETED terminal fact is authoritative even when its result text is
            // blank; a local submission failure must not overwrite it and drop the accepted batch.
            boolean isPersistedCompleted = saved.state == MemberState.COMPLETED;
            return (isSameState && isSameResult) || hasSavedResult || isPersistedCompleted ? saved : local;
        }
        if (localRank == 0) {
            return local;
        }
        return saved;
    }

    private static int memberStateRank(MemberState state) {
        return switch (state) {
            case COMPLETED, FAILED, TIMED_OUT -> 3;
            case INPUT_REQUIRED -> 2;
            case DELEGATION_PENDING -> 1;
            case RUNNING, QUEUED -> 0;
        };
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void mergeCallbackResults(RemoteInvocationBatch batch, String shadowId) {
        Map<?, ?> snapshot = readBatchSnapshot(shadowId)
                .filter(saved -> batch.batchId.equals(stringValue(saved.get("batchId"))))
                .orElseThrow(() -> new IllegalStateException("REMOTE_BATCH_PARENT_MISMATCH"));
        RemoteInvocationBatch latest = batchMapper.restore(snapshot, batch.request, batch.parentTaskId, batch.observer);
        Map<String, Member> savedMembers = new LinkedHashMap<>();
        latest.members.forEach(member -> savedMembers.put(member.toolCallId, member));
        batch.members.replaceAll(member -> mergeMember(batch, member, savedMembers.get(member.toolCallId)));
    }

    private static Member mergeMember(RemoteInvocationBatch batch, Member local, Member saved) {
        if (saved == null) {
            return local;
        }
        if (!batch.resumedMembers.containsKey(local.toolCallId)) {
            return saved;
        }
        boolean hasTerminalCallback = saved.state == MemberState.COMPLETED || saved.state == MemberState.FAILED;
        return hasTerminalCallback && local.state != MemberState.COMPLETED
                && local.remoteTaskId.equals(saved.remoteTaskId) ? saved : local;
    }

    private void deleteShadow(String parentTaskId) {
        try {
            taskStore.delete(shadowTaskId(parentTaskId));
        } catch (IllegalStateException ex) {
            log.warn("Failed to delete shadow task parentTaskId={}", parentTaskId, ex);
        }
    }

    private void saveShadow(RemoteInvocationBatch batch, String state) {
        Map<String, Object> snapshot = batchMapper.snapshot(batch, state);
        taskStore.save(Task.builder().id(shadowTaskId(batch.parentTaskId)).contextId(batch.request.getConversationId())
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, null, OffsetDateTime.now()))
                .metadata(Map.of(REMOTE_BATCH, snapshot)).build(), true);
        syncDeadline(batch);
    }

    private void replayEarlyCallbacks(RemoteInvocationBatch batch) {
        String shadowId = shadowTaskId(batch.parentTaskId);
        for (Task callback : state.takeEarlyCallbacks(batch)) {
            recoverShadow(shadowId, callback);
        }
    }

    void completeResume(ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        if (!(metadata.get("runtime.remoteToolResults") instanceof Map<?, ?>)) {
            return;
        }
        String batchId = stringValue(metadata.get(REMOTE_BATCH_ID));
        if (batchId.isBlank()) {
            return;
        }
        String parentTaskId = parentTaskId(request);
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Task shadow = taskStore.get(shadowId);
                if (shadow != null && shadow.metadata() != null
                        && shadow.metadata().get(REMOTE_BATCH) instanceof Map<?, ?> batch
                        && batchId.equals(stringValue(batch.get("batchId")))) {
                    taskStore.delete(shadow.id());
                    removePendingInputNotification(parentTaskId, batchId);
                }
            }
        }
        notifyClosedCorrelations(removeAsyncBatch(parentTaskId, batchId));
        clearDeadlineState(parentTaskId, batchId);
        releaseCoreResumeClaim(parentTaskId, batchId);
    }

    void abortResume(ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        if (metadata.get("runtime.remoteToolResults") instanceof Map<?, ?>) {
            String parentTaskId = parentTaskId(request);
            String batchId = stringValue(metadata.get(REMOTE_BATCH_ID));
            releaseCoreResumeClaim(parentTaskId, batchId);
        }
    }

    /**
     * Cleans up an async {@code resume=false} batch after its direct answer was delivered.
     *
     * <p>Only an async batch whose shadow still matches {@code batchId} and carries
     * {@code shouldResume == false} is removed. Each cleanup step is best-effort and
     * independent so one failure does not block the others or mask the caller's outcome;
     * sync batches and {@code shouldResume == true} batches are complete no-ops.</p>
     *
     * @param request current request identifying the parent task
     * @param batchId delivered batch id
     */
    void completeDirectDelivery(ServeRequest request, String batchId) {
        if (request == null || request.getMetadata() == null || batchId == null || batchId.isBlank()) {
            return;
        }
        String parentTaskId = parentTaskId(request);
        String shadowId = shadowTaskId(parentTaskId);
        boolean isAsyncDirectBatch = false;
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Task shadow = taskStore.get(shadowId);
                if (shadow != null && shadow.metadata() != null
                        && shadow.metadata().get(REMOTE_BATCH) instanceof Map<?, ?> rawBatch
                        && batchId.equals(stringValue(rawBatch.get("batchId")))) {
                    RemoteInvocationBatch batch = restoreCallbackBatch(shadow, rawBatch);
                    isAsyncDirectBatch = !batch.shouldResume && batch.isAsyncDelegation;
                    if (isAsyncDirectBatch) {
                        try {
                            taskStore.delete(shadow.id());
                        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException
                                | UnsupportedOperationException ex) {
                            log.warn("Direct delivery shadow delete failed parentTaskId={} batchId={}",
                                    parentTaskId, batchId, ex);
                        }
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Direct delivery cleanup failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            return;
        }
        if (!isAsyncDirectBatch) {
            return;
        }
        clearDeadlineState(parentTaskId, batchId);
        try {
            notifyClosedCorrelations(removeAsyncBatch(parentTaskId, batchId));
        } catch (RuntimeException ex) {
            log.warn("Direct delivery correlation cleanup failed parentTaskId={} batchId={}", parentTaskId,
                    batchId, ex);
        }
        removePendingInputNotification(parentTaskId, batchId);
        try {
            releaseCoreResumeClaim(parentTaskId, batchId);
        } catch (RuntimeException ex) {
            log.warn("Direct delivery resume claim release failed parentTaskId={} batchId={}", parentTaskId,
                    batchId, ex);
        }
    }

    /**
     * Releases a pre-claimed async {@code resume=false} direct delivery that was not delivered
     * (cancelled or failed before delivery) so the retained shadow can be retried.
     *
     * <p>The shadow and correlation index are preserved; the batch returns to its natural async
     * state and only after the shadow save succeeds is the core resume claim released. A failed
     * save keeps the claim to avoid a RESUMING shadow without a claim.</p>
     *
     * @param request current request identifying the parent task
     * @param batchId pre-claimed batch id
     */
    void releaseDirectDeliveryForRetry(ServeRequest request, String batchId) {
        if (request == null || request.getMetadata() == null || batchId == null || batchId.isBlank()) {
            return;
        }
        String parentTaskId = parentTaskId(request);
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return;
                }
                RemoteInvocationBatch batch = loaded.get();
                if (batch.shouldResume || !batch.isResuming) {
                    return;
                }
                batch.isResuming = false;
                try {
                    saveShadow(batch, asyncShadowState(batch));
                } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
                    log.warn("Direct delivery retry release save failed; keeping claim parentTaskId={} batchId={}",
                            parentTaskId, batchId, ex);
                    return;
                }
                releaseCoreResumeClaim(parentTaskId, batchId);
            }
        } catch (RuntimeException ex) {
            log.warn("Direct delivery retry release failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
        }
    }

    private List<String> removeAsyncBatch(String parentTaskId, String batchId) {
        List<String> closed = new ArrayList<>();
        correlationIndex.forEach((correlationId, binding) -> {
            if (binding.parentTaskId().equals(parentTaskId) && binding.batchId().equals(batchId)) {
                closed.add(correlationId);
            }
        });
        correlationIndex.values().removeIf(binding -> binding.parentTaskId().equals(parentTaskId)
                && binding.batchId().equals(batchId));
        for (String correlationId : closed) {
            markClosedCorrelationLocked(correlationId);
        }
        return closed;
    }

    private void markClosedCorrelationLocked(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return;
        }
        long now = deadlineClock.getAsLong();
        closedCorrelations.entrySet().removeIf(entry -> now - entry.getValue() > CLOSED_CORRELATION_TTL_MS);
        while (closedCorrelations.size() >= CLOSED_CORRELATION_MAX_ENTRIES) {
            String eldest = closedCorrelations.keySet().stream().findFirst().orElse(null);
            if (eldest == null) {
                break;
            }
            closedCorrelations.remove(eldest);
        }
        closedCorrelations.put(correlationId, now);
    }

    /**
     * Dispatches async close notifications without holding shadow/parent/correlation locks.
     *
     * @param correlationIds correlations closed by the caller
     */
    private void notifyClosedCorrelations(List<String> correlationIds) {
        if (correlationIds == null || correlationIds.isEmpty()) {
            return;
        }
        for (String correlationId : correlationIds) {
            if (correlationId == null || correlationId.isBlank()) {
                continue;
            }
            for (RemoteAsyncDelegationSink.AsyncClosedListener listener : closedListeners) {
                try {
                    listener.onCorrelationClosed(correlationId);
                } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                        | java.util.concurrent.CompletionException ex) {
                    log.warn("Async close listener failed correlationId={}", correlationId, ex);
                }
            }
        }
    }

    private boolean isClosedCorrelation(String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return false;
        }
        Long closedAt = closedCorrelations.get(correlationId);
        if (closedAt == null) {
            return false;
        }
        if (deadlineClock.getAsLong() - closedAt > CLOSED_CORRELATION_TTL_MS) {
            closedCorrelations.remove(correlationId, closedAt);
            return false;
        }
        return true;
    }

    void enableAsyncDelegation(boolean isEnabled) {
        this.isAsyncDelegationEnabled = isEnabled;
    }

    void registerClosedListener(RemoteAsyncDelegationSink.AsyncClosedListener listener) {
        if (listener != null) {
            closedListeners.add(listener);
        }
    }

    void configureAsyncTimeouts(long executionNoticeTimeoutMs, long resultTimeoutMs) {
        this.executionNoticeTimeoutMs = executionNoticeTimeoutMs > 0L
                ? executionNoticeTimeoutMs : ASYNC_TIMEOUT_DISABLED;
        this.resultTimeoutMs = resultTimeoutMs > 0L ? resultTimeoutMs : ASYNC_TIMEOUT_DISABLED;
    }

    void configureAsyncDeadlines(long responseTimeoutMs, LongSupplier clock) {
        if (responseTimeoutMs > 0L) {
            this.executionNoticeTimeoutMs = responseTimeoutMs;
            this.resultTimeoutMs = responseTimeoutMs;
        }
        if (clock != null) {
            this.deadlineClock = clock;
        }
    }

    private void syncDeadline(RemoteInvocationBatch batch) {
        if (!batch.isAsyncDelegation) {
            return;
        }
        String key = deadlineKey(batch.parentTaskId, batch.batchId);
        Member earliest = earliestActiveMember(batch);
        if (earliest == null || earliest.deadlineMillisEpoch <= 0) {
            scheduledDeadlines.remove(key);
            deadlineRetries.remove(key);
            cancelDeadlineFuture(key);
            return;
        }
        long deadline = earliest.deadlineMillisEpoch;
        Long previous = scheduledDeadlines.put(key, deadline);
        if (previous != null && previous == deadline) {
            return;
        }
        scheduleDeadlineTask(batch.parentTaskId, batch.batchId, key, deadline);
    }

    private void scheduleDeadlineTask(String parentTaskId, String batchId, String key, long deadlineMillisEpoch) {
        long delay = Math.max(0L, deadlineMillisEpoch - deadlineClock.getAsLong());
        try {
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> expireDeadlines(parentTaskId, batchId, deadlineMillisEpoch), delay, TimeUnit.MILLISECONDS);
            replaceDeadlineFuture(key, future);
        } catch (RejectedExecutionException ex) {
            cancelDeadlineFuture(key);
            rescheduleDeadlineAfterFailure(parentTaskId, batchId, key, deadlineMillisEpoch, ex);
        }
    }

    private void replaceDeadlineFuture(String key, ScheduledFuture<?> future) {
        ScheduledFuture<?> previous = deadlineFutures.put(key, future);
        if (previous != null) {
            previous.cancel(false);
        }
        if (isClosed.get() && deadlineFutures.remove(key, future)) {
            future.cancel(false);
        }
    }

    private void cancelDeadlineFuture(String key) {
        ScheduledFuture<?> future = deadlineFutures.remove(key);
        if (future != null) {
            future.cancel(false);
        }
    }

    private void clearDeadlineState(String parentTaskId, String batchId) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return;
        }
        String key = deadlineKey(parentTaskId, batchId);
        scheduledDeadlines.remove(key);
        deadlineRetries.remove(key);
        cancelDeadlineFuture(key);
    }

    /**
     * Retains the deadline obligation and schedules a bounded-backoff retry after a transient
     * persistence or scheduling failure so a member can never be stranded in an active state.
     *
     * @param parentTaskId parent task id
     * @param batchId batch id
     * @param key deadline tracking key
     * @param expectedDeadlineMillisEpoch expected earliest active deadline value
     * @param cause failure that triggered the retry
     */
    private void rescheduleDeadlineAfterFailure(String parentTaskId, String batchId, String key,
            long expectedDeadlineMillisEpoch, Throwable cause) {
        scheduledDeadlines.putIfAbsent(key, expectedDeadlineMillisEpoch);
        DeadlineRetry retry = deadlineRetries.compute(key, (ignored, existing) -> {
            int attempt = existing != null && existing.deadlineMillisEpoch() == expectedDeadlineMillisEpoch
                    ? existing.attempt() + 1 : 1;
            return new DeadlineRetry(expectedDeadlineMillisEpoch, attempt);
        });
        long remaining = Math.max(0L, expectedDeadlineMillisEpoch - deadlineClock.getAsLong());
        long delay = Math.max(deadlineRetryDelayMs(retry.attempt()), remaining);
        log.warn("Deadline scheduling retry parentTaskId={} batchId={} expectedDeadline={} attempt={} delayMs={}",
                parentTaskId, batchId, expectedDeadlineMillisEpoch, retry.attempt(), delay, cause);
        try {
            ScheduledFuture<?> future = scheduler.schedule(
                    () -> expireDeadlines(parentTaskId, batchId, expectedDeadlineMillisEpoch), delay,
                    TimeUnit.MILLISECONDS);
            replaceDeadlineFuture(key, future);
        } catch (RejectedExecutionException ex) {
            log.error("Deadline scheduling retry rejected; executor unavailable parentTaskId={} batchId={} "
                    + "expectedDeadline={}", parentTaskId, batchId, expectedDeadlineMillisEpoch, ex);
        }
    }

    private static long deadlineRetryDelayMs(int attempt) {
        long delay = DEADLINE_RETRY_INITIAL_DELAY_MS;
        for (int index = 1; index < attempt && delay < DEADLINE_RETRY_MAX_DELAY_MS; index++) {
            delay = Math.min(delay * 2, DEADLINE_RETRY_MAX_DELAY_MS);
        }
        return delay;
    }

    private void clearDeadlineRetry(String key, long expectedDeadlineMillisEpoch) {
        deadlineRetries.computeIfPresent(key,
                (ignored, existing) -> existing.deadlineMillisEpoch() == expectedDeadlineMillisEpoch ? null
                        : existing);
    }

    private static String deadlineKey(String parentTaskId, String batchId) {
        return parentTaskId + "|" + batchId;
    }

    private static Member earliestActiveMember(RemoteInvocationBatch batch) {
        Member earliest = null;
        for (Member member : batch.members) {
            if (!isActiveMemberState(member.state) || member.deadlineMillisEpoch <= 0) {
                continue;
            }
            if (earliest == null || member.deadlineMillisEpoch < earliest.deadlineMillisEpoch) {
                earliest = member;
            }
        }
        return earliest;
    }

    private static boolean isActiveMemberState(MemberState state) {
        return state == MemberState.QUEUED || state == MemberState.RUNNING || state == MemberState.DELEGATION_PENDING;
    }

    private static long nextActiveDeadline(RemoteInvocationBatch batch) {
        Member earliest = earliestActiveMember(batch);
        return earliest == null ? 0L : earliest.deadlineMillisEpoch;
    }

    /**
     * Expires active members whose member deadline is due. Stale callbacks whose expected
     * deadline no longer matches any active member are discarded without mutation.
     *
     * @param parentTaskId parent task id
     * @param batchId batch id
     * @param expectedDeadlineMillisEpoch expected earliest active deadline value
     * @return next earliest active deadline, 0 when none, -1 when the callback is stale
     */
    long expireDeadlines(String parentTaskId, String batchId, long expectedDeadlineMillisEpoch) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()
                || expectedDeadlineMillisEpoch <= 0) {
            return -1;
        }
        String shadowId = shadowTaskId(parentTaskId);
        String key = deadlineKey(parentTaskId, batchId);
        DeadlineExpiry expiry;
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                expiry = expireDeadlinesLocked(parentTaskId, batchId, shadowId, key, expectedDeadlineMillisEpoch);
            }
        } catch (RuntimeException ex) {
            rescheduleDeadlineAfterFailure(parentTaskId, batchId, key, expectedDeadlineMillisEpoch, ex);
            return -1;
        }
        if (!expiry.advanceToken().isEmpty()) {
            tryAdvance(parentTaskId, batchId, expiry.advanceToken());
        }
        return expiry.nextDeadline();
    }

    private DeadlineExpiry expireDeadlinesLocked(String parentTaskId, String batchId, String shadowId, String key,
            long expectedDeadlineMillisEpoch) {
        Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
        if (loaded.isEmpty()) {
            clearDeadlineTracking(key, expectedDeadlineMillisEpoch);
            return new DeadlineExpiry(-1L, "");
        }
        RemoteInvocationBatch batch = loaded.get();
        if (!hasMatchedExpectedDeadline(batch, expectedDeadlineMillisEpoch)) {
            clearDeadlineTracking(key, expectedDeadlineMillisEpoch);
            // A previous expire may have persisted the terminal deadline state and then thrown before
            // returning (e.g. lost write acknowledgement). If the durable batch is already result-ready
            // and round-exited, finish the idempotent continuation instead of stranding the parent.
            return new DeadlineExpiry(-1L, advanceTokenFor(batch));
        }
        scheduledDeadlines.remove(key, expectedDeadlineMillisEpoch);
        expireActiveMembers(batch, deadlineClock.getAsLong());
        long nextDeadline = nextActiveDeadline(batch);
        try {
            saveShadow(batch, asyncShadowState(batch));
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            rescheduleDeadlineAfterFailure(parentTaskId, batchId, key, expectedDeadlineMillisEpoch, ex);
            return new DeadlineExpiry(-1L, "");
        }
        clearDeadlineRetry(key, expectedDeadlineMillisEpoch);
        return new DeadlineExpiry(nextDeadline, advanceTokenFor(batch));
    }

    private static boolean hasMatchedExpectedDeadline(RemoteInvocationBatch batch, long expectedDeadlineMillisEpoch) {
        return batch.members.stream().anyMatch(member -> isActiveMemberState(member.state)
                && member.deadlineMillisEpoch == expectedDeadlineMillisEpoch);
    }

    private static String advanceTokenFor(RemoteInvocationBatch batch) {
        return batch.isResultReady && batch.isRoundExited && !batch.executionRoundId.isBlank()
                ? batch.executionRoundId : "";
    }

    private void clearDeadlineTracking(String key, long expectedDeadlineMillisEpoch) {
        boolean isRemoved = scheduledDeadlines.remove(key, expectedDeadlineMillisEpoch);
        clearDeadlineRetry(key, expectedDeadlineMillisEpoch);
        if (isRemoved || !scheduledDeadlines.containsKey(key)) {
            cancelDeadlineFuture(key);
        }
    }

    private void expireActiveMembers(RemoteInvocationBatch batch, long now) {
        for (Member member : batch.members) {
            if (!isActiveMemberState(member.state) || member.deadlineMillisEpoch <= 0
                    || member.deadlineMillisEpoch > now) {
                continue;
            }
            String reasonCode;
            String message;
            String stage;
            if (member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_EXECUTION_NOTICE) {
                reasonCode = "EXECUTION_NOTICE_TIMEOUT";
                message = "Remote execution notice timeout";
                stage = "WAITING_EXECUTION_NOTICE";
            } else if (member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_RESULT) {
                reasonCode = "RESULT_TIMEOUT";
                message = "Remote result timeout";
                stage = "WAITING_RESULT";
            } else {
                member.deadlineMillisEpoch = 0L;
                continue;
            }
            member.fail(MemberState.FAILED, "REMOTE_UNAVAILABLE", message);
            Map<String, Object> fact = new LinkedHashMap<>(member.terminalFact == null ? Map.of()
                    : member.terminalFact);
            fact.put("reasonCode", reasonCode);
            fact.put("lastKnownStage", stage);
            member.terminalFact = fact;
        }
        batch.isResultReady = isResultReady(batch);
    }

    AsyncParentGate parentGate() {
        return parentTaskId -> perParentStripes.get(
                Math.floorMod(parentTaskId == null ? 0 : parentTaskId.hashCode(), perParentStripes.size())).acquire();
    }

    private ReentrantLock perCorrelationLock(String correlationId) {
        return perCorrelationLocks.get(
                Math.floorMod(correlationId == null ? 0 : correlationId.hashCode(), perCorrelationLocks.size()));
    }

    void admissionHandoff(TaskAdmissionHandoff handoff) {
        this.admissionHandoff = handoff;
    }

    void ticketContinuation(ContinuationDispatcher dispatcher) {
        if (dispatcher != null) {
            this.ticketContinuation = dispatcher;
        }
    }

    AsyncDelegationReceipt acceptAccepted(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncAccepted accepted) {
        return acceptFact(accepted.correlationId(), pollTicketOrNull,
                new SinkFact(SinkFactKind.ACCEPTED, accepted, null, null, null));
    }

    AsyncDelegationReceipt acceptInputRequired(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncInputRequired input) {
        return acceptFact(input.correlationId(), pollTicketOrNull,
                new SinkFact(SinkFactKind.INPUT_REQUIRED, null, input, null, null));
    }

    AsyncDelegationReceipt acceptTerminalTask(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        return acceptFact(terminal.correlationId(), pollTicketOrNull,
                new SinkFact(SinkFactKind.TERMINAL, null, null, terminal, null));
    }

    AsyncDelegationReceipt acceptFailure(Optional<PollTicket> pollTicketOrNull,
            RemoteAsyncDelegationSink.AsyncFailure failure) {
        return acceptFact(failure.correlationId(), pollTicketOrNull,
                new SinkFact(SinkFactKind.FAILURE, null, null, null, failure));
    }

    private AsyncDelegationReceipt acceptFact(String correlationId, Optional<PollTicket> pollTicketOrNull,
            SinkFact fact) {
        boolean isDispatched = false;
        boolean isTicketHandled = false;
        try {
            if (correlationId == null || correlationId.isBlank()) {
                return AsyncDelegationReceipt.CONFLICT;
            }
            SinkOutcome outcome = applySink(correlationId, fact);
            AsyncDelegationReceipt receipt = outcome.receipt();
            if (receipt != AsyncDelegationReceipt.PERSISTED && receipt != AsyncDelegationReceipt.IDEMPOTENT) {
                return receipt;
            }
            PostHandling handling = handleSinkPost(outcome.post(), pollTicketOrNull);
            isDispatched = handling.isDispatched();
            isTicketHandled = handling.isTicketHandled();
            return receipt;
        } finally {
            if (!isDispatched && !isTicketHandled) {
                closeTicket(pollTicketOrNull);
            }
        }
    }

    private PostHandling handleSinkPost(SinkPost post, Optional<PollTicket> pollTicketOrNull) {
        if (post.kind() == SinkPostKind.PROJECT) {
            return handleProjectPost(post, pollTicketOrNull);
        }
        if (post.kind() == SinkPostKind.ADVANCE) {
            return handleAdvancePost(post, pollTicketOrNull);
        }
        return new PostHandling(false, false);
    }

    private PostHandling handleProjectPost(SinkPost post, Optional<PollTicket> pollTicketOrNull) {
        // Return the response permit before any potentially slow input projection; the
        // projection/notification path is ticket-free and resumes later via pending scan.
        closeTicket(pollTicketOrNull);
        boolean isProjected = false;
        try {
            isProjected = projectPendingInput(post.parentTaskId(), post.batchId());
        } catch (A2AError | IllegalStateException | IllegalArgumentException
                | UnsupportedOperationException | TaskStoreException ex) {
            log.warn("Pending input projection failed parentTaskId={} batchId={}",
                    post.parentTaskId(), post.batchId(), ex);
        }
        pendingAdvanceAdd(post.parentTaskId(), post.batchId(), post.roundToken(),
                isProjected && !hasPendingInputNotification(post.parentTaskId()));
        return new PostHandling(false, true);
    }

    private PostHandling handleAdvancePost(SinkPost post, Optional<PollTicket> pollTicketOrNull) {
        Optional<PollTicket> ticket = Objects.requireNonNullElse(pollTicketOrNull, Optional.empty());
        if (hasPendingInputNotification(post.parentTaskId())) {
            // Publication must not run while the response permit is held; return the
            // permit first and let pending advance resume after draining.
            closeTicket(ticket);
            drainPendingInputNotificationSafely(post.parentTaskId());
            pendingAdvanceAdd(post.parentTaskId(), post.batchId(), post.roundToken(),
                    !hasPendingInputNotification(post.parentTaskId()));
            return new PostHandling(false, true);
        }
        if (ticket.isEmpty() && finiteResponseQuotaEnabled()) {
            pendingAdvanceAdd(post.parentTaskId(), post.batchId(), post.roundToken(), true);
            return new PostHandling(false, false);
        }
        AdvanceResult result = tryAdvanceWithTicket(post.parentTaskId(), post.batchId(), post.roundToken(),
                ticket.orElse(null));
        boolean isDispatched = result == AdvanceResult.DISPATCHED || result == AdvanceResult.HANDED_OFF;
        if (!isDispatched) {
            pendingAdvanceAdd(post.parentTaskId(), post.batchId(), post.roundToken(), false);
        }
        return new PostHandling(isDispatched, false);
    }

    private boolean finiteResponseQuotaEnabled() {
        TaskAdmissionHandoff handoff = admissionHandoff;
        return handoff != null && handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE);
    }

    private static void closeTicket(Optional<PollTicket> ticket) {
        Optional<PollTicket> safeTicket = Objects.requireNonNullElse(ticket, Optional.empty());
        safeTicket.ifPresent(PollTicket::closeIfCurrent);
    }

    private static long backoffDelayMillis(int attempts) {
        int exponent = Math.max(0, Math.min(attempts - 1, 5));
        return Math.min(PENDING_BACKOFF_MAX_MS, PENDING_BACKOFF_BASE_MS << exponent);
    }

    private void pendingAdvanceAdd(String parentTaskId, String batchId, String roundToken, boolean isImmediate) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return;
        }
        String key = parentTaskId + "|" + batchId;
        String token = roundToken == null ? "" : roundToken;
        long now = System.currentTimeMillis();
        synchronized (pendingAdvanceLock) {
            PendingAdvanceEntry existing = pendingAdvance.get(key);
            if (existing == null) {
                PendingAdvanceEntry entry = new PendingAdvanceEntry(parentTaskId, batchId, token);
                if (!isImmediate) {
                    entry.attempts = 1;
                    entry.nextEligibleAt = now + backoffDelayMillis(1);
                }
                pendingAdvance.put(key, entry);
                return;
            }
            existing.roundToken = token;
            if (isImmediate) {
                existing.attempts = 0;
                existing.nextEligibleAt = 0L;
                pendingAdvance.remove(key);
                pendingAdvance.put(key, existing);
            } else {
                existing.attempts = Math.min(existing.attempts + 1, 16);
                existing.nextEligibleAt = now + backoffDelayMillis(existing.attempts);
            }
        }
    }

    private void pendingAdvanceBackoff(PendingAdvanceEntry entry) {
        String key = entry.parentTaskId + "|" + entry.batchId;
        long now = System.currentTimeMillis();
        synchronized (pendingAdvanceLock) {
            PendingAdvanceEntry existing = pendingAdvance.get(key);
            PendingAdvanceEntry target = existing != null ? existing : entry;
            target.roundToken = "";
            target.attempts = Math.min(target.attempts + 1, 16);
            target.nextEligibleAt = now + backoffDelayMillis(target.attempts);
            if (existing == null) {
                pendingAdvance.put(key, target);
            }
        }
    }

    private void removePendingAdvance(String parentTaskId, String batchId) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return;
        }
        synchronized (pendingAdvanceLock) {
            pendingAdvance.remove(parentTaskId + "|" + batchId);
        }
    }

    private boolean hasPendingInputNotification(String parentTaskId) {
        return parentTaskId != null && !parentTaskId.isBlank()
                && pendingInputNotifications.containsKey(parentTaskId);
    }

    AsyncDelegationReceipt onAccepted(RemoteAsyncDelegationSink.AsyncAccepted accepted) {
        return dispatchSink(accepted.correlationId(), new SinkFact(SinkFactKind.ACCEPTED, accepted, null, null,
                null));
    }

    AsyncDelegationReceipt onInputRequired(RemoteAsyncDelegationSink.AsyncInputRequired input) {
        return dispatchSink(input.correlationId(), new SinkFact(SinkFactKind.INPUT_REQUIRED, null, input, null,
                null));
    }

    AsyncDelegationReceipt onTerminalTask(RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        return dispatchSink(terminal.correlationId(), new SinkFact(SinkFactKind.TERMINAL, null, null, terminal,
                null));
    }

    AsyncDelegationReceipt onRejectedOrFailed(RemoteAsyncDelegationSink.AsyncFailure failure) {
        return dispatchSink(failure.correlationId(), new SinkFact(SinkFactKind.FAILURE, null, null, null, failure));
    }

    private AsyncDelegationReceipt dispatchSink(String correlationId, SinkFact fact) {
        if (correlationId == null || correlationId.isBlank()) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        SinkOutcome outcome = applySink(correlationId, fact);
        runPost(outcome.post());
        return outcome.receipt();
    }

    private SinkOutcome applySink(String correlationId, SinkFact fact) {
        ReentrantLock correlationLock = perCorrelationLock(correlationId);
        correlationLock.lock();
        try {
            CorrelationBinding binding = correlationIndex.get(correlationId);
            if (binding == null) {
                if (isClosedCorrelation(correlationId)) {
                    log.info("Closed correlation for async sink fact correlationId={} reason=CLOSED", correlationId);
                    return new SinkOutcome(AsyncDelegationReceipt.CLOSED, SinkPost.none());
                }
                log.info("Unknown correlation for async sink fact correlationId={} reason=UNKNOWN_CORRELATION",
                        correlationId);
                return new SinkOutcome(AsyncDelegationReceipt.UNKNOWN_CORRELATION, SinkPost.none());
            }
            return applySinkUnderShadowLock(correlationId, binding, fact);
        } finally {
            correlationLock.unlock();
        }
    }

    private SinkOutcome applySinkUnderShadowLock(String correlationId, CorrelationBinding binding, SinkFact fact) {
        String shadowId = shadowTaskId(binding.parentTaskId());
        synchronized (shadowLock(shadowId)) {
            Task shadow;
            try {
                shadow = taskStore.get(shadowId);
            } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
                log.warn("Sink shadow read failed correlationId={}", correlationId, ex);
                return new SinkOutcome(AsyncDelegationReceipt.RETRYABLE, SinkPost.none());
            }
            if (!isBatchShadow(shadow)) {
                // Binding exists but the shadow was removed (batch already resumed/cleaned): deterministic unknown.
                return new SinkOutcome(AsyncDelegationReceipt.UNKNOWN_CORRELATION, SinkPost.none());
            }
            Map<?, ?> rawBatch = (Map<?, ?>) shadow.metadata().get(REMOTE_BATCH);
            if (!binding.batchId().equals(stringValue(rawBatch.get("batchId")))
                    || !binding.parentTaskId().equals(stringValue(rawBatch.get("parentTaskId")))) {
                return new SinkOutcome(AsyncDelegationReceipt.CONFLICT, SinkPost.none());
            }
            Optional<RemoteInvocationBatch> restored = restoreSinkBatch(correlationId, shadow, rawBatch);
            if (restored.isEmpty()) {
                return new SinkOutcome(AsyncDelegationReceipt.RETRYABLE, SinkPost.none());
            }
            return applySinkFactToBatch(correlationId, restored.get(), binding, fact);
        }
    }

    private Optional<RemoteInvocationBatch> restoreSinkBatch(String correlationId, Task shadow,
            Map<?, ?> rawBatch) {
        try {
            return Optional.of(restoreCallbackBatch(shadow, rawBatch));
        } catch (IllegalStateException | IllegalArgumentException ex) {
            log.warn("Sink shadow restore failed correlationId={}", correlationId, ex);
            return Optional.empty();
        }
    }

    private SinkOutcome applySinkFactToBatch(String correlationId, RemoteInvocationBatch batch,
            CorrelationBinding binding, SinkFact fact) {
        Member member = batch.members.stream()
                .filter(candidate -> binding.toolCallId().equals(candidate.toolCallId))
                .findFirst().orElse(null);
        if (member == null) {
            return new SinkOutcome(AsyncDelegationReceipt.CONFLICT, SinkPost.none());
        }
        if (member.correlationId == null || member.correlationId.isBlank()) {
            member.correlationId = correlationId;
        } else if (!member.correlationId.equals(correlationId)) {
            return new SinkOutcome(AsyncDelegationReceipt.CONFLICT, SinkPost.none());
        } else {
            member.correlationId = correlationId;
        }
        AsyncDelegationReceipt receipt = applySinkFact(batch, member, fact);
        if (receipt == AsyncDelegationReceipt.PERSISTED) {
            batch.isResultReady = isResultReady(batch);
            if (!saveSinkShadow(correlationId, batch)) {
                return new SinkOutcome(AsyncDelegationReceipt.RETRYABLE, SinkPost.none());
            }
        }
        SinkPost post = planSinkPost(correlationId, batch, binding, fact, receipt);
        return new SinkOutcome(receipt, post);
    }

    private boolean saveSinkShadow(String correlationId, RemoteInvocationBatch batch) {
        if (resetParents.contains(batch.parentTaskId)) {
            return false;
        }
        try {
            saveShadow(batch, asyncShadowState(batch));
            return true;
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            log.warn("Sink shadow save failed correlationId={}", correlationId, ex);
            return false;
        }
    }

    private SinkPost planSinkPost(String correlationId, RemoteInvocationBatch batch, CorrelationBinding binding,
            SinkFact fact, AsyncDelegationReceipt receipt) {
        if (receipt != AsyncDelegationReceipt.PERSISTED && receipt != AsyncDelegationReceipt.IDEMPOTENT) {
            return SinkPost.none();
        }
        try {
            return postFor(batch, binding, fact);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            log.warn("Sink post planning failed correlationId={}", correlationId, ex);
            return SinkPost.none();
        }
    }

    private void runPost(SinkPost post) {
        try {
            if (post.kind() == SinkPostKind.NONE) {
                return;
            }
            if (post.kind() == SinkPostKind.PROJECT) {
                projectPendingInput(post.parentTaskId(), post.batchId());
            } else {
                tryAdvance(post.parentTaskId(), post.batchId(), post.roundToken());
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Async sink post action failed kind={} parentTaskId={} batchId={}", post.kind(),
                    post.parentTaskId(), post.batchId(), ex);
        }
    }

    private SinkPost postFor(RemoteInvocationBatch batch, CorrelationBinding binding, SinkFact fact) {
        if (batch.isInputProjectionPending) {
            return new SinkPost(SinkPostKind.PROJECT, binding.parentTaskId(), binding.batchId(),
                    batch.executionRoundId);
        }
        if (batch.isResultReady && batch.isRoundExited && !batch.executionRoundId.isBlank()) {
            return new SinkPost(SinkPostKind.ADVANCE, binding.parentTaskId(), binding.batchId(),
                    batch.executionRoundId);
        }
        return SinkPost.none();
    }

    private AsyncDelegationReceipt applySinkFact(RemoteInvocationBatch batch, Member member, SinkFact fact) {
        return switch (fact.kind()) {
            case ACCEPTED -> applyAcceptedFact(member, fact.accepted());
            case INPUT_REQUIRED -> applyInputRequiredFact(batch, member, fact.input());
            case TERMINAL -> applyTerminalFact(batch, member, fact.terminal());
            case FAILURE -> applyFailureFact(member, fact.failure());
        };
    }

    private AsyncDelegationReceipt applyAcceptedFact(Member member, RemoteAsyncDelegationSink.AsyncAccepted accepted) {
        if (member.isTerminal()) {
            return hasText(member.remoteTaskId) && member.remoteTaskId.equals(accepted.remoteTaskId())
                    ? AsyncDelegationReceipt.IDEMPOTENT : AsyncDelegationReceipt.CONFLICT;
        }
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()
                && !member.remoteTaskId.equals(accepted.remoteTaskId())) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        boolean isSameRemote = hasText(member.remoteTaskId) && member.remoteTaskId.equals(accepted.remoteTaskId());
        if (!accepted.isExecutionNotice()) {
            if (isSameRemote) {
                member.isCurrentInvocationAccepted = true;
                member.isSubmissionAccepted = true;
                return AsyncDelegationReceipt.IDEMPOTENT;
            }
            try {
                batchMapper.applyAccepted(member, accepted);
            } catch (IllegalArgumentException ex) {
                return AsyncDelegationReceipt.CONFLICT;
            }
            member.isCurrentInvocationAccepted = true;
            member.isSubmissionAccepted = true;
            return AsyncDelegationReceipt.PERSISTED;
        }
        if (member.isExecutionNoticeReceived && isSameRemote) {
            member.isCurrentInvocationAccepted = true;
            member.isSubmissionAccepted = true;
            return AsyncDelegationReceipt.IDEMPOTENT;
        }
        try {
            batchMapper.applyAccepted(member, accepted);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isCurrentInvocationAccepted = true;
        member.isSubmissionAccepted = true;
        member.isExecutionNoticeReceived = true;
        long now = deadlineClock.getAsLong();
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED) {
            return AsyncDelegationReceipt.PERSISTED;
        }
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_RESULT) {
            return AsyncDelegationReceipt.PERSISTED;
        }
        member.waitPhase = RemoteInvocationBatch.WaitPhase.WAITING_RESULT;
        member.deadlineMillisEpoch = deadlineFor(resultTimeoutMs, now);
        member.resultRemainingMillis = -1L;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private AsyncDelegationReceipt applyInputRequiredFact(RemoteInvocationBatch batch, Member member,
            RemoteAsyncDelegationSink.AsyncInputRequired input) {
        if (member.isTerminal()) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()
                && !member.remoteTaskId.equals(input.remoteTaskId())) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        String incomingState = input.task().status().state().name();
        String incomingPrompt = RemoteInvocationBatchMapper.inputPrompt(input.task());
        boolean isSameInput = member.state == MemberState.INPUT_REQUIRED
                && hasText(member.remoteTaskId) && member.remoteTaskId.equals(input.remoteTaskId())
                && incomingState.equals(member.inputRequiredState)
                && java.util.Objects.equals(incomingPrompt, member.inputPrompt);
        if (isSameInput) {
            member.isCurrentInvocationAccepted = true;
            member.isSubmissionAccepted = true;
            member.isExecutionNoticeReceived = true;
            if (member.waitPhase != RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED) {
                member.waitPhase = RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED;
                member.deadlineMillisEpoch = 0L;
            }
            return AsyncDelegationReceipt.IDEMPOTENT;
        }
        long remaining = pausedRemaining(member, deadlineClock.getAsLong());
        try {
            batchMapper.applyInputRequired(member, input);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isCurrentInvocationAccepted = true;
        member.isSubmissionAccepted = true;
        member.isExecutionNoticeReceived = true;
        member.waitPhase = RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED;
        member.deadlineMillisEpoch = 0L;
        member.resultRemainingMillis = remaining;
        batch.isInputProjectionPending = true;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private long pausedRemaining(Member member, long now) {
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.PAUSED_INPUT_REQUIRED) {
            return member.resultRemainingMillis;
        }
        if (member.waitPhase == RemoteInvocationBatch.WaitPhase.WAITING_RESULT) {
            return member.deadlineMillisEpoch > 0L ? Math.max(0L, member.deadlineMillisEpoch - now) : -1L;
        }
        return resultTimeoutMs > 0L ? resultTimeoutMs : -1L;
    }

    private AsyncDelegationReceipt applyTerminalFact(RemoteInvocationBatch batch, Member member,
            RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        if (terminal.bodyState() != RemoteAsyncDelegationSink.BodyState.COMPLETE || terminal.task() == null) {
            log.warn("Rejected facts-only terminal task without full body parentTaskId={} batchId={} toolCallId={} "
                    + "correlationId={} remoteTaskId={}", batch.parentTaskId, batch.batchId, member.toolCallId,
                    terminal.correlationId(), terminal.remoteTaskId());
            return AsyncDelegationReceipt.CONFLICT;
        }
        if (member.isTerminal()) {
            if (batchMapper.upgradeTerminalBody(member, terminal)) {
                return AsyncDelegationReceipt.PERSISTED;
            }
            return batchMapper.sameTerminalTask(member, terminal)
                    ? AsyncDelegationReceipt.IDEMPOTENT : AsyncDelegationReceipt.CONFLICT;
        }
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()
                && !member.remoteTaskId.equals(terminal.remoteTaskId())) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        try {
            batchMapper.applyTerminalFacts(member, terminal);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isSubmissionAccepted = true;
        member.isExecutionNoticeReceived = true;
        member.isInputProjectionPending = false;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private AsyncDelegationReceipt applyFailureFact(Member member, RemoteAsyncDelegationSink.AsyncFailure failure) {
        if (member.isTerminal()) {
            return member.state == MemberState.FAILED
                    && java.util.Objects.equals(member.errorMessage,
                            RemoteInvocationBatchMapper.failureMessage(failure))
                    ? AsyncDelegationReceipt.IDEMPOTENT : AsyncDelegationReceipt.CONFLICT;
        }
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank() && failure.remoteTaskId() != null
                && !member.remoteTaskId.equals(failure.remoteTaskId())) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        try {
            batchMapper.applyFailure(member, failure);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isSubmissionAccepted = true;
        member.isExecutionNoticeReceived = true;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private boolean projectPendingInput(String parentTaskId, String batchId) {
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return false;
                }
                RemoteInvocationBatch batch = loaded.get();
                if (!batch.isInputProjectionPending) {
                    return false;
                }
                boolean isProjected = projectInputInline(batch, parentTaskId);
                if (isProjected) {
                    saveShadow(batch, asyncShadowState(batch));
                }
                return isProjected;
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Input projection failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            return false;
        } finally {
            // Publish outside the parent gate/shadow lock so a slow or failing subscription
            // notification never blocks projection of other requests.
            drainPendingInputNotificationSafely(parentTaskId);
        }
    }

    private static boolean hasAcceptedSubmission(RemoteInvocationBatch batch) {
        return batch.members.stream().anyMatch(member -> member.isSubmissionAccepted
                || member.isCurrentInvocationAccepted
                || member.state == MemberState.DELEGATION_PENDING
                || member.state == MemberState.INPUT_REQUIRED
                || member.state == MemberState.COMPLETED
                || member.bodyState != RemoteInvocationBatch.BodyState.NONE);
    }

    private static boolean isResultReady(RemoteInvocationBatch batch) {
        return !batch.members.isEmpty() && batch.members.stream().allMatch(member ->
                member.state == MemberState.COMPLETED || member.state == MemberState.FAILED
                        || member.state == MemberState.TIMED_OUT);
    }

    private static String asyncShadowState(RemoteInvocationBatch batch) {
        if (batch.members.stream().anyMatch(member -> member.state == MemberState.INPUT_REQUIRED)) {
            return "WAITING_INPUT";
        }
        if (batch.members.stream().anyMatch(member -> member.state == MemberState.QUEUED
                || member.state == MemberState.RUNNING || member.state == MemberState.DELEGATION_PENDING)) {
            return RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE;
        }
        if (batch.isResuming) {
            return RemoteInvocationBatch.SHADOW_STATE_RESUMING;
        }
        if (!batch.isRoundExited) {
            return RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE;
        }
        return READY_TO_RESUME;
    }

    Optional<String> beginExecutionRound(String parentTaskId, String batchId) {
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return Optional.empty();
                }
                RemoteInvocationBatch batch = loaded.get();
                String token = UUID.randomUUID().toString();
                batch.executionRoundId = token;
                batch.isRoundExited = false;
                batch.isWaitingPersisted = false;
                batch.isResultReady = false;
                saveShadow(batch, asyncShadowState(batch));
                return Optional.of(token);
            }
        }
    }

    boolean markWaitingPersisted(String parentTaskId, String batchId, String roundToken) {
        if (roundToken == null || roundToken.isBlank()) {
            return false;
        }
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty() || !roundToken.equals(loaded.get().executionRoundId)) {
                    return false;
                }
                RemoteInvocationBatch batch = loaded.get();
                batch.isWaitingPersisted = true;
                saveShadow(batch, asyncShadowState(batch));
                return true;
            }
        }
    }

    boolean markRoundExited(String parentTaskId, String batchId, String roundToken) {
        if (roundToken == null || roundToken.isBlank()) {
            return false;
        }
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return false;
                }
                RemoteInvocationBatch batch = loaded.get();
                if (!roundToken.equals(batch.executionRoundId) || !batch.isWaitingPersisted) {
                    return false;
                }
                batch.isRoundExited = true;
                saveShadow(batch, asyncShadowState(batch));
            }
        }
        AdvanceOutcome outcome = tryAdvanceOutcome(parentTaskId, batchId, roundToken);
        if (outcome == AdvanceOutcome.NOT_READY) {
            pendingAdvanceAdd(parentTaskId, batchId, roundToken, false);
        }
        if (outcome == AdvanceOutcome.QUOTA_UNAVAILABLE) {
            pendingAdvanceAdd(parentTaskId, batchId, roundToken, true);
        }
        return true;
    }

    boolean tryAdvance(String parentTaskId, String batchId, String roundToken) {
        return tryAdvanceOutcome(parentTaskId, batchId, roundToken) == AdvanceOutcome.ADVANCED;
    }

    private AdvanceOutcome tryAdvanceOutcome(String parentTaskId, String batchId, String roundToken) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return AdvanceOutcome.NOT_READY;
        }
        // Project input-required notifications without holding a response permit; only resume
        // dispatch acquires a ticket.
        boolean isProjected = projectPendingInput(parentTaskId, batchId);
        if (hasPendingInputNotification(parentTaskId)) {
            // Input-required notification must be persisted before any resumed-round events.
            return AdvanceOutcome.NOT_READY;
        }
        Optional<String> readyToken = resumeReadyToken(parentTaskId, batchId, roundToken);
        if (readyToken.isEmpty()) {
            return isProjected ? AdvanceOutcome.ADVANCED : AdvanceOutcome.NOT_READY;
        }
        PollTicket ticket = null;
        TaskAdmissionHandoff handoff = admissionHandoff;
        if (handoff != null && handoff.isEnabled(TaskAdmissionHandoff.Scope.RESPONSE)) {
            Optional<PollTicket> acquired = handoff.tryAcquireForPoll(TaskAdmissionHandoff.Scope.RESPONSE);
            if (acquired.isEmpty()) {
                return AdvanceOutcome.QUOTA_UNAVAILABLE;
            }
            ticket = acquired.get();
        }
        boolean isHandedOff = false;
        try {
            AdvanceResult result = tryAdvanceWithTicket(parentTaskId, batchId, readyToken.get(), ticket);
            isHandedOff = result == AdvanceResult.DISPATCHED || result == AdvanceResult.HANDED_OFF;
            if (isHandedOff || result == AdvanceResult.EARLY_RESULT) {
                return AdvanceOutcome.ADVANCED;
            }
            return isProjected ? AdvanceOutcome.ADVANCED : AdvanceOutcome.NOT_READY;
        } finally {
            if (!isHandedOff && ticket != null) {
                ticket.closeIfCurrent();
            }
        }
    }

    private Optional<String> resumeReadyToken(String parentTaskId, String batchId, String roundToken) {
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return Optional.empty();
                }
                RemoteInvocationBatch batch = loaded.get();
                if (!batch.isResultReady || !batch.isRoundExited || batch.isResuming
                        || batch.executionRoundId.isBlank()) {
                    return Optional.empty();
                }
                if (roundToken != null && !roundToken.isBlank() && !roundToken.equals(batch.executionRoundId)) {
                    return Optional.empty();
                }
                return Optional.of(batch.executionRoundId);
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Resume readiness check failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            return Optional.empty();
        }
    }

    private AdvanceResult tryAdvanceWithTicket(String parentTaskId, String batchId, String roundToken,
            PollTicket ticketOrNull) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()
                || roundToken == null || roundToken.isBlank()) {
            return AdvanceResult.NOT_ADVANCED;
        }
        AdvanceDecision decision = prepareAdvance(parentTaskId, batchId, roundToken);
        if (decision.isEarlyReturn()) {
            return decision.isResult() ? AdvanceResult.EARLY_RESULT : AdvanceResult.NOT_ADVANCED;
        }
        try {
            ContinuationDispatcher continuationDispatcher = ticketContinuation;
            if (continuationDispatcher == null) {
                return AdvanceResult.NOT_ADVANCED;
            }
            // Clear any pre-dispatch pending entry before invoking the continuation so a
            // synchronous defer inside accept() can register its own fresh entry safely.
            removePendingAdvance(parentTaskId, batchId);
            continuationDispatcher.accept(decision.request().orElseThrow(), ticketOrNull);
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Continuation dispatch failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            failResume(parentTaskId, batchId, roundToken, "RESUME_FAILED");
            return AdvanceResult.NOT_ADVANCED;
        }
        if (!hasValidResumeClaim(parentTaskId, batchId)) {
            return AdvanceResult.HANDED_OFF;
        }
        return AdvanceResult.DISPATCHED;
    }

    boolean tryAdvancePending() {
        long now = System.currentTimeMillis();
        List<PendingAdvanceEntry> due = new ArrayList<>(PENDING_SCAN_BATCH);
        synchronized (pendingAdvanceLock) {
            for (PendingAdvanceEntry entry : pendingAdvance.values()) {
                if (due.size() >= PENDING_SCAN_BATCH) {
                    break;
                }
                if (entry.nextEligibleAt <= now) {
                    due.add(entry);
                }
            }
        }
        for (PendingAdvanceEntry entry : due) {
            AdvanceOutcome outcome = tryAdvanceOutcome(entry.parentTaskId, entry.batchId, entry.roundToken);
            if (outcome == AdvanceOutcome.ADVANCED) {
                removePendingAdvance(entry);
                return true;
            }
            if (outcome == AdvanceOutcome.NOT_READY) {
                pendingAdvanceBackoff(entry);
            }
            if (outcome == AdvanceOutcome.QUOTA_UNAVAILABLE) {
                keepPendingAdvanceImmediate(entry);
            }
        }
        List<String> batch = nextCorrelationScanBatch();
        for (String correlationId : batch) {
            if (tryAdvanceCorrelation(correlationId)) {
                return true;
            }
        }
        return false;
    }

    private void removePendingAdvance(PendingAdvanceEntry entry) {
        synchronized (pendingAdvanceLock) {
            String key = entry.parentTaskId + "|" + entry.batchId;
            if (pendingAdvance.get(key) == entry) {
                pendingAdvance.remove(key);
            }
        }
    }

    private void keepPendingAdvanceImmediate(PendingAdvanceEntry entry) {
        synchronized (pendingAdvanceLock) {
            PendingAdvanceEntry existing = pendingAdvance.get(entry.parentTaskId + "|" + entry.batchId);
            if (existing != null) {
                existing.nextEligibleAt = 0L;
                existing.attempts = 0;
            }
        }
    }

    private boolean isBatchBackedOff(String parentTaskId, String batchId, long now) {
        synchronized (pendingAdvanceLock) {
            PendingAdvanceEntry entry = pendingAdvance.get(parentTaskId + "|" + batchId);
            return entry != null && entry.nextEligibleAt > now;
        }
    }

    private List<String> nextCorrelationScanBatch() {
        List<String> batch = new ArrayList<>(CORRELATION_SCAN_BATCH);
        synchronized (correlationScanLock) {
            int visited = 0;
            while (visited < CORRELATION_SCAN_BATCH) {
                if (!correlationScanIterator.hasNext()) {
                    correlationScanIterator = correlationIndex.keySet().iterator();
                    if (!correlationScanIterator.hasNext()) {
                        break;
                    }
                }
                batch.add(correlationScanIterator.next());
                visited++;
            }
        }
        return batch;
    }

    private boolean tryAdvanceCorrelation(String correlationId) {
        CorrelationBinding binding = correlationIndex.get(correlationId);
        if (binding == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (now < binding.nextEligibleAt) {
            return false;
        }
        if (isBatchBackedOff(binding.parentTaskId(), binding.batchId(), now)) {
            return false;
        }
        AdvanceOutcome outcome = tryAdvanceOutcome(binding.parentTaskId(), binding.batchId(), "");
        if (outcome == AdvanceOutcome.ADVANCED) {
            binding.backoffAttempts.set(0);
            binding.nextEligibleAt = 0L;
            return true;
        }
        if (outcome == AdvanceOutcome.NOT_READY) {
            int attempts = Math.min(binding.backoffAttempts.incrementAndGet(), 16);
            binding.nextEligibleAt = System.currentTimeMillis() + backoffDelayMillis(attempts);
        } else {
            binding.backoffAttempts.set(0);
            binding.nextEligibleAt = 0L;
        }
        return false;
    }

    void onRecoveryDeferred(String parentTaskId, String batchId, String roundToken, String recoveryClaimId,
            String reason) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return;
        }
        boolean isReleased = releasePreClaimedResume(parentTaskId, batchId, roundToken);
        if (isReleased) {
            log.info("Recovery deferred parentTaskId={} batchId={} roundToken={} claimId={} reason={}", parentTaskId,
                    batchId, roundToken, recoveryClaimId, reason);
            pendingAdvanceAdd(parentTaskId, batchId, "", false);
        } else {
            log.warn("Recovery deferred release found no resuming batch parentTaskId={} batchId={} roundToken={} "
                    + "reason={}", parentTaskId, batchId, roundToken, reason);
        }
    }

    private AdvanceDecision prepareAdvance(String parentTaskId, String batchId, String roundToken) {
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return AdvanceDecision.early(false);
                }
                RemoteInvocationBatch batch = loaded.get();
                if (!roundToken.equals(batch.executionRoundId)) {
                    return AdvanceDecision.early(false);
                }
                if (batch.isInputProjectionPending || hasPendingInputNotification(parentTaskId)
                        || !batch.isResultReady || !batch.isRoundExited) {
                    // Projection/notification runs ticket-free before dispatch; if a concurrent
                    // projection/notification became pending, leave it for the next ticket-free tick.
                    return AdvanceDecision.early(false);
                }
                Optional<ServeRequest> request = prepareAdvanceResume(batch, parentTaskId, batchId, roundToken);
                if (request.isEmpty()) {
                    return AdvanceDecision.early(false);
                }
                return AdvanceDecision.continueWith(request.get());
            }
        }
    }

    private Optional<ServeRequest> prepareAdvanceResume(RemoteInvocationBatch batch, String parentTaskId,
            String batchId, String roundToken) {
        Task parentTask;
        try {
            parentTask = taskStore.get(parentTaskId);
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (!RemoteAsyncDelegationSink.parentTaskMatchesBatch(parentTask, batchId)) {
            return Optional.empty();
        }
        if (!state.claimCoreResume(parentTaskId, batchId)) {
            return Optional.empty();
        }
        batch.isResuming = true;
        try {
            saveShadow(batch, RemoteInvocationBatch.SHADOW_STATE_RESUMING);
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            releaseCoreResumeClaim(parentTaskId, batchId);
            return Optional.empty();
        }
        return Optional.ofNullable(buildPreClaimedContinuationRequest(batch, parentTaskId, batchId, roundToken,
                parentTask));
    }

    private ServeRequest buildPreClaimedContinuationRequest(RemoteInvocationBatch batch, String parentTaskId,
            String batchId, String roundToken, Task parentTask) {
        ServeRequest fallback = new ServeRequest();
        fallback.setConversationId(batch.request.getConversationId());
        Map<String, Object> snapshot = batchMapper.snapshot(batch, RemoteInvocationBatch.SHADOW_STATE_RESUMING);
        ServeRequest continuationRequest = batchMapper.continuationRequest(snapshot, fallback);
        Map<String, Object> metadata = new LinkedHashMap<>(continuationRequest.getMetadata());
        Map<?, ?> interrupt = parentTask != null && parentTask.status() != null
                && parentTask.status().message() != null && parentTask.status().message().metadata() != null
                && parentTask.status().message().metadata().get("_interrupt") instanceof Map<?, ?> value
                        ? value : null;
        RemoteInvocationBatchMapper.putResumeMetadata(metadata, parentTaskId, batchId, interrupt);
        metadata.put(PRE_CLAIMED_METADATA_KEY, batchId);
        metadata.put(ROUND_TOKEN_METADATA_KEY, roundToken);
        continuationRequest.setMetadata(metadata);
        return continuationRequest;
    }

    Optional<AsyncRoundSnapshot> roundSnapshot(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return Optional.empty();
        }
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Task shadow;
                try {
                    shadow = taskStore.get(shadowId);
                } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
                    log.warn("Shadow read failed for round snapshot parentTaskId={}", parentTaskId, ex);
                    return Optional.empty();
                }
                if (!isBatchShadow(shadow)) {
                    return Optional.empty();
                }
                Map<?, ?> rawBatch = (Map<?, ?>) shadow.metadata().get(REMOTE_BATCH);
                RemoteInvocationBatch batch;
                try {
                    batch = restoreCallbackBatch(shadow, rawBatch);
                } catch (IllegalStateException | IllegalArgumentException ex) {
                    return Optional.empty();
                }
                Map<String, AsyncMemberSnapshot> members = new LinkedHashMap<>();
                for (Member member : batch.members) {
                    members.put(member.toolCallId, new AsyncMemberSnapshot(member.toolCallId, member.correlationId,
                            member.remoteTaskId, member.state.name(), member.deadlineMillisEpoch));
                }
                return Optional.of(new AsyncRoundSnapshot(parentTaskId, batch.batchId,
                        stringValue(rawBatch.get("state")), batch.executionRoundId, batch.isAsyncDelegation,
                        batch.isResultReady, batch.isRoundExited, batch.isWaitingPersisted, batch.isResuming, members));
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Round snapshot failed parentTaskId={}", parentTaskId, ex);
            return Optional.empty();
        }
    }

    boolean releasePreClaimedResume(String parentTaskId, String batchId, String roundToken) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return false;
        }
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isEmpty()) {
                    return false;
                }
                RemoteInvocationBatch batch = loaded.get();
                if (!batch.isResuming) {
                    return false;
                }
                if (roundToken != null && !roundToken.isBlank() && !roundToken.equals(batch.executionRoundId)) {
                    log.info("Recovery deferred token differs from current pre-claimed round; releasing current "
                            + "attempt parentTaskId={} batchId={} requestedRoundToken={} currentRoundToken={}",
                            parentTaskId, batchId, roundToken, batch.executionRoundId);
                }
                // A deferred attempt never adopted/started: restore the resumable state even when
                // the attempt had already persisted a fresh round token that cleared ready flags.
                batch.isResuming = false;
                batch.isResultReady = true;
                batch.isRoundExited = true;
                batch.isWaitingPersisted = true;
                saveShadow(batch, asyncShadowState(batch));
                releaseCoreResumeClaim(parentTaskId, batchId);
                return true;
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Release pre-claimed resume failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            return false;
        }
    }

    boolean failResume(String parentTaskId, String batchId, String roundToken, String reasonCode) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return false;
        }
        String code = reasonCode == null || reasonCode.isBlank() ? "RESUME_FAILED" : reasonCode;
        String shadowId = shadowTaskId(parentTaskId);
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Optional<RemoteInvocationBatch> loaded = loadAsyncBatch(shadowId, parentTaskId, batchId);
                if (loaded.isPresent()) {
                    RemoteInvocationBatch batch = loaded.get();
                    if (roundToken != null && !roundToken.isBlank() && !roundToken.equals(batch.executionRoundId)) {
                        return false;
                    }
                    // Keep the shadow in RESUMING with no valid claim so a later client resume cannot reopen
                    // READY_TO_RESUME or re-run Core; late old facts remain idempotent/conflict.
                    batch.isResuming = true;
                    try {
                        saveShadow(batch, RemoteInvocationBatch.SHADOW_STATE_RESUMING);
                    } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
                        log.warn("Failed to persist resume failure shadow parentTaskId={} batchId={}", parentTaskId,
                                batchId, ex);
                    }
                    state.removeBatch(batch);
                }
                clearDeadlineState(parentTaskId, batchId);
                releaseCoreResumeClaim(parentTaskId, batchId);
                failParentTask(parentTaskId, batchId, code);
                return true;
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Fail resume failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            releaseCoreResumeClaim(parentTaskId, batchId);
            failParentTask(parentTaskId, batchId, code);
            return false;
        }
    }

    private void failParentTask(String parentTaskId, String batchId, String reasonCode) {
        try {
            Task parent = taskStore.get(parentTaskId);
            if (parent == null || parent.status() == null || parent.status().state().isFinal()) {
                return;
            }
            Message message = Message.builder().role(Message.Role.ROLE_AGENT)
                    .parts(List.of(new TextPart(reasonCode)))
                    .metadata(Map.of("errorCode", reasonCode, "businessCode", reasonCode,
                            "batchId", batchId == null ? "" : batchId))
                    .build();
            Task failed = Task.builder(parent)
                    .status(new TaskStatus(TaskState.TASK_STATE_FAILED, message, OffsetDateTime.now())).build();
            taskStore.save(failed, true);
        } catch (RuntimeException ex) {
            log.warn("Failed to mark parent task FAILED parentTaskId={} reason={}", parentTaskId, reasonCode, ex);
        }
    }

    private Optional<RemoteInvocationBatch> loadAsyncBatch(String shadowId, String parentTaskId, String batchId) {
        Task shadow = taskStore.get(shadowId);
        if (!isBatchShadow(shadow)) {
            return Optional.empty();
        }
        Map<?, ?> rawBatch = (Map<?, ?>) shadow.metadata().get(REMOTE_BATCH);
        if (!batchId.equals(stringValue(rawBatch.get("batchId")))) {
            return Optional.empty();
        }
        RemoteInvocationBatch batch = restoreCallbackBatch(shadow, rawBatch);
        syncDeadline(batch);
        return Optional.of(batch);
    }

    private boolean projectInputInline(RemoteInvocationBatch batch, String parentTaskId) {
        Task parent;
        try {
            parent = taskStore.get(parentTaskId);
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            return false;
        }
        if (parent == null || parent.status() == null) {
            return false;
        }
        TaskState parentState = parent.status().state();
        if (parentState == TaskState.TASK_STATE_WORKING || parentState == TaskState.TASK_STATE_SUBMITTED) {
            return false;
        }
        if (!RemoteAsyncDelegationSink.parentTaskMatchesBatch(parent, batch.batchId)) {
            return false;
        }
        List<Member> pending = batch.members.stream().filter(member -> member.isInputProjectionPending).toList();
        if (pending.isEmpty()) {
            batch.isInputProjectionPending = false;
            return true;
        }
        Task updated = buildProjectedParentTask(batch, parent);
        pending.forEach(member -> member.isInputProjectionPending = false);
        batch.isInputProjectionPending = false;
        // Registered inside the caller's parent gate + shadow lock only after the projected
        // parent task/message was built. The status update is persisted by the SDK event pipeline
        // in drainPendingInputNotification; no direct parent taskStore.save happens here. The
        // empty-pending early return above clears the flag without registering or publishing.
        registerPendingInputNotification(parentTaskId, parent.contextId(), updated.status().message(),
                batch.batchId, batch.executionRoundId);
        return true;
    }

    private static Task buildProjectedParentTask(RemoteInvocationBatch batch, Task parent) {
        Map<String, Object> messageMetadata = new LinkedHashMap<>();
        if (parent.status().message() != null && parent.status().message().metadata() != null) {
            messageMetadata.putAll(parent.status().message().metadata());
        }
        if (!messageMetadata.containsKey("runtime.deferredInputScope")) {
            messageMetadata.put("runtime.deferredInputScope", deferredInputScope(batch.request));
        }
        if (!messageMetadata.containsKey("runtime.deferredInputIds")) {
            messageMetadata.put("runtime.deferredInputIds", List.of());
        }
        Map<String, Object> interrupt = messageMetadata.get("_interrupt") instanceof Map<?, ?> rawInterrupt
                ? new LinkedHashMap<>(copyMap(rawInterrupt)) : new LinkedHashMap<>();
        interrupt.putAll(RemoteInvocationBatchMapper.publicInterrupt(batch));
        String prompt = String.valueOf(interrupt.get("message"));
        messageMetadata.put("_interrupt", interrupt);
        messageMetadata.put("batchId", batch.batchId);
        Message message = Message.builder().role(Message.Role.ROLE_AGENT).parts(new TextPart(prompt))
                .metadata(messageMetadata).build();
        return Task.builder().id(parent.id()).contextId(parent.contextId())
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED, message, OffsetDateTime.now()))
                .metadata(parent.metadata()).artifacts(parent.artifacts()).history(parent.history()).build();
    }

    private void registerPendingInputNotification(String parentTaskId, String contextId, Message message,
            String batchId, String roundToken) {
        if (parentTaskId == null || parentTaskId.isBlank() || message == null) {
            return;
        }
        PendingInputNotification notification = new PendingInputNotification(parentTaskId, contextId, message, batchId,
                roundToken);
        while (true) {
            ParentInputNotificationQueue queue = pendingInputNotifications.computeIfAbsent(parentTaskId,
                    ignored -> new ParentInputNotificationQueue());
            synchronized (queue.lock) {
                // A drainer may remove an empty queue concurrently; never append to a detached queue.
                if (pendingInputNotifications.get(parentTaskId) != queue) {
                    continue;
                }
                queue.notifications.addLast(notification);
                return;
            }
        }
    }

    private void scheduleInputNotificationRetry(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank() || isClosed.get()) {
            return;
        }
        if (inputNotificationRetries.containsKey(parentTaskId)) {
            return;
        }
        int attempt = inputNotificationRetryAttempts.merge(parentTaskId, 1, Integer::sum);
        long multiplier = 1L << Math.min(attempt - 1, 6);
        long delay = Math.min(INPUT_NOTIFICATION_RETRY_MAX_MS, INPUT_NOTIFICATION_RETRY_INITIAL_MS * multiplier);
        try {
            ScheduledFuture<?> future = scheduler.schedule(() -> {
                inputNotificationRetries.remove(parentTaskId);
                if (isClosed.get()) {
                    return;
                }
                if (pendingInputNotifications.get(parentTaskId) == null) {
                    inputNotificationRetryAttempts.remove(parentTaskId);
                    return;
                }
                drainPendingInputNotificationSafely(parentTaskId);
            }, delay, TimeUnit.MILLISECONDS);
            ScheduledFuture<?> prior = inputNotificationRetries.putIfAbsent(parentTaskId, future);
            if (prior != null) {
                future.cancel(false);
            }
        } catch (RejectedExecutionException rejected) {
            inputNotificationRetries.remove(parentTaskId);
            log.warn("Input-required notification retry rejected parentTaskId={}", parentTaskId);
        }
    }

    private void cancelInputNotificationRetry(String parentTaskId) {
        ScheduledFuture<?> future = inputNotificationRetries.remove(parentTaskId);
        if (future != null) {
            future.cancel(false);
        }
        inputNotificationRetryAttempts.remove(parentTaskId);
    }

    private void drainPendingInputNotificationSafely(String parentTaskId) {
        try {
            drainPendingInputNotification(parentTaskId);
        } catch (RuntimeException ex) {
            log.warn("Input-required notification drain failed parentTaskId={}", parentTaskId, ex);
        }
    }

    /**
     * Publishes pending input-required notifications for a parent strictly in registration order.
     * Only the queue head may be claimed and published. When another thread already claimed the
     * head, waits a bounded time for its completion and stops on timeout so callers never spin.
     *
     * @param parentTaskId parent task id
     */
    private void drainPendingInputNotification(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return;
        }
        while (true) {
            ParentInputNotificationQueue queue = pendingInputNotifications.get(parentTaskId);
            if (queue == null) {
                return;
            }
            DrainHead head = claimNextNotification(parentTaskId, queue);
            if (head.isRetry()) {
                continue;
            }
            if (head.isDone()) {
                return;
            }
            if (head.cancelled() != null) {
                head.cancelled().published.complete(null);
                continue;
            }
            if (!head.isClaimedByCurrentThread()) {
                if (!awaitPendingInputPublished(head.notification())) {
                    return;
                }
                continue;
            }
            if (!publishClaimedNotification(parentTaskId, queue, head.notification())) {
                // Persistence failed: keep the head pending (unclaimed) and schedule a bounded retry so a
                // single-member input-required fact is eventually visible without another inbound fact.
                scheduleInputNotificationRetry(parentTaskId);
                return;
            }
            inputNotificationRetryAttempts.remove(parentTaskId);
        }
    }

    private DrainHead claimNextNotification(String parentTaskId, ParentInputNotificationQueue queue) {
        synchronized (queue.lock) {
            if (pendingInputNotifications.get(parentTaskId) != queue) {
                return DrainHead.retry();
            }
            PendingInputNotification head = queue.notifications.peekFirst();
            if (head == null) {
                pendingInputNotifications.remove(parentTaskId, queue);
                inputNotificationRetryAttempts.remove(parentTaskId);
                return DrainHead.done();
            }
            if (head.isCancelled) {
                queue.notifications.pollFirst();
                if (queue.notifications.isEmpty()) {
                    pendingInputNotifications.remove(parentTaskId, queue);
                    inputNotificationRetryAttempts.remove(parentTaskId);
                }
                return DrainHead.cancelled(head);
            }
            if (!head.isClaimed) {
                head.isClaimed = true;
                return DrainHead.claimed(head);
            }
            return DrainHead.waitFor(head);
        }
    }

    private boolean publishClaimedNotification(String parentTaskId, ParentInputNotificationQueue queue,
            PendingInputNotification notification) {
        boolean isPublished = false;
        try {
            isPublished = publishPendingInputNotification(queue, notification);
        } finally {
            if (!isPublished) {
                synchronized (queue.lock) {
                    notification.isClaimed = false;
                }
            } else {
                synchronized (queue.lock) {
                    if (queue.notifications.peekFirst() == notification) {
                        queue.notifications.pollFirst();
                    } else {
                        queue.notifications.remove(notification);
                    }
                    if (queue.notifications.isEmpty()) {
                        pendingInputNotifications.remove(parentTaskId, queue);
                    }
                }
                // Remove the head before completing published so a waiter that wakes up cannot
                // observe the already-published head still sitting at the queue front.
                notification.published.complete(null);
            }
        }
        return isPublished;
    }

    private boolean publishPendingInputNotification(ParentInputNotificationQueue queue,
            PendingInputNotification notification) {
        BiPredicate<Task, Message> notifier = inputNotifier;
        if (notifier == null) {
            return true;
        }
        synchronized (queue.lock) {
            if (notification.isCancelled) {
                return true;
            }
        }
        Task parent;
        try {
            parent = taskStore.get(notification.parentTaskId());
        } catch (RuntimeException ex) {
            log.warn("Input-required notification parent read failed parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId(), ex);
            return false;
        }
        if (parent == null) {
            log.debug("Skipping stale input-required notification for missing parent parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId());
            return true;
        }
        if (parent.status() != null && parent.status().state() != null
                && parent.status().state().isFinal()) {
            log.debug("Skipping stale input-required notification for terminal parent parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId());
            return true;
        }
        synchronized (queue.lock) {
            if (notification.isCancelled) {
                return true;
            }
        }
        try {
            boolean isPublished = notifier.test(parent, notification.message());
            if (!isPublished) {
                log.warn("Input-required notification was not persisted parentTaskId={} batchId={}",
                        notification.parentTaskId(), notification.batchId());
            }
            return isPublished;
        } catch (RuntimeException ex) {
            log.warn("Input-required notification failed parentTaskId={} batchId={}", notification.parentTaskId(),
                    notification.batchId(), ex);
            return false;
        }
    }

    private boolean awaitPendingInputPublished(PendingInputNotification notification) {
        try {
            notification.published.get(INPUT_NOTIFICATION_WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException ex) {
            log.warn("Timed out waiting for input-required notification parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId());
            return false;
        } catch (InterruptedException ex) {
            log.warn("Interrupted waiting for input-required notification parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId());
            return false;
        } catch (ExecutionException ex) {
            log.warn("Input-required notification wait failed parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId(), ex);
            return false;
        }
    }

    void removePendingInputNotification(String parentTaskId, String batchId) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return;
        }
        try {
            while (true) {
                ParentInputNotificationQueue queue = pendingInputNotifications.get(parentTaskId);
                if (queue == null) {
                    return;
                }
                List<PendingInputNotification> cancelled = new ArrayList<>();
                synchronized (queue.lock) {
                    if (pendingInputNotifications.get(parentTaskId) != queue) {
                        continue;
                    }
                    Iterator<PendingInputNotification> iterator = queue.notifications.iterator();
                    while (iterator.hasNext()) {
                        PendingInputNotification notification = iterator.next();
                        if (batchId.equals(notification.batchId())) {
                            notification.isCancelled = true;
                            iterator.remove();
                            cancelled.add(notification);
                        }
                    }
                    if (queue.notifications.isEmpty()) {
                        pendingInputNotifications.remove(parentTaskId, queue);
                        cancelInputNotificationRetry(parentTaskId);
                    }
                }
                for (PendingInputNotification notification : cancelled) {
                    notification.published.complete(null);
                }
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to remove pending input-required notification parentTaskId={} batchId={}",
                    parentTaskId, batchId, ex);
        }
    }

    /**
     * Removes all pending input-required notifications for a parent task (defensive cleanup on
     * conversation reset or coordinator stop).
     *
     * @param parentTaskId parent task id
     */
    void clearPendingInputNotification(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return;
        }
        try {
            while (true) {
                ParentInputNotificationQueue queue = pendingInputNotifications.get(parentTaskId);
                if (queue == null) {
                    return;
                }
                List<PendingInputNotification> cancelled = new ArrayList<>();
                synchronized (queue.lock) {
                    if (pendingInputNotifications.get(parentTaskId) != queue) {
                        continue;
                    }
                    cancelled.addAll(queue.notifications);
                    for (PendingInputNotification notification : cancelled) {
                        notification.isCancelled = true;
                    }
                    queue.notifications.clear();
                    pendingInputNotifications.remove(parentTaskId, queue);
                }
                for (PendingInputNotification notification : cancelled) {
                    notification.published.complete(null);
                }
                return;
            }
        } catch (RuntimeException ex) {
            log.warn("Failed to clear pending input-required notifications parentTaskId={}", parentTaskId, ex);
        }
    }

    private void clearAllPendingInputNotifications() {
        for (String parentTaskId : new ArrayList<>(pendingInputNotifications.keySet())) {
            clearPendingInputNotification(parentTaskId);
        }
    }

    /**
     * Closes async batch state owned by a Task being removed during conversation reset.
     *
     * @param taskId parent or shadow Task id being reset
     */
    void closeAsyncBatchForTask(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        Set<String> parents = new LinkedHashSet<>();
        if (hasAsyncStateForParent(taskId)) {
            parents.add(taskId);
        }
        String shadowPrefix = SHADOW_PREFIX + agentId + ":";
        if (taskId.startsWith(shadowPrefix) && taskId.length() > shadowPrefix.length()) {
            String parentTaskId = taskId.substring(shadowPrefix.length());
            if (hasAsyncStateForParent(parentTaskId)) {
                parents.add(parentTaskId);
            }
        }
        for (String parentTaskId : parents) {
            closeAsyncBatchForParent(parentTaskId);
        }
    }

    private boolean hasAsyncStateForParent(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return false;
        }
        if (correlationIndex.values().stream()
                .anyMatch(binding -> parentTaskId.equals(binding.parentTaskId()))) {
            return true;
        }
        if (pendingInputNotifications.containsKey(parentTaskId)) {
            return true;
        }
        if (queuedExpiryFutures.keySet().stream()
                .anyMatch(invocation -> parentTaskId.equals(invocation.batch().parentTaskId))) {
            return true;
        }
        String prefix = parentTaskId + "|";
        if (scheduledDeadlines.keySet().stream().anyMatch(key -> key.startsWith(prefix))
                || deadlineRetries.keySet().stream().anyMatch(key -> key.startsWith(prefix))) {
            return true;
        }
        return state.hasActiveBatch(parentTaskId);
    }

    private void closeAsyncBatchForParent(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return;
        }
        resetParents.add(parentTaskId);
        String shadowId = shadowTaskId(parentTaskId);
        List<String> closedCorrelationIds = new ArrayList<>();
        try (AsyncParentGate.Permit permit = parentGate().acquire(parentTaskId)) {
            synchronized (shadowLock(shadowId)) {
                Set<String> batchIds = new LinkedHashSet<>();
                correlationIndex.forEach((correlationId, binding) -> {
                    if (parentTaskId.equals(binding.parentTaskId())) {
                        batchIds.add(binding.batchId());
                    }
                });
                if (batchIds.isEmpty()) {
                    readBatchSnapshot(shadowId).ifPresent(raw -> {
                        String batchId = stringValue(raw.get("batchId"));
                        if (!batchId.isBlank()) {
                            batchIds.add(batchId);
                        }
                    });
                }
                state.removeActiveBatch(parentTaskId);
                cancelQueuedExpiriesForParent(parentTaskId);
                for (String batchId : batchIds) {
                    closedCorrelationIds.addAll(removeAsyncBatch(parentTaskId, batchId));
                    removePendingInputNotification(parentTaskId, batchId);
                    String key = deadlineKey(parentTaskId, batchId);
                    scheduledDeadlines.remove(key);
                    deadlineRetries.remove(key);
                    cancelDeadlineFuture(key);
                }
                clearPendingInputNotification(parentTaskId);
                String deadlinePrefix = parentTaskId + "|";
                scheduledDeadlines.keySet().removeIf(key -> key.startsWith(deadlinePrefix));
                deadlineRetries.keySet().removeIf(key -> key.startsWith(deadlinePrefix));
                for (String key : new ArrayList<>(deadlineFutures.keySet())) {
                    if (key.startsWith(deadlinePrefix)) {
                        cancelDeadlineFuture(key);
                    }
                }
            }
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Close async batch for reset failed parentTaskId={}", parentTaskId, ex);
        }
        notifyClosedCorrelations(closedCorrelationIds);
    }

    private static Map<String, Object> deferredInputScope(ServeRequest request) {
        String tenant = request.getTenantId() == null ? "" : request.getTenantId();
        String space = request.getSpaceId() == null || request.getSpaceId().isBlank() ? "default"
                : request.getSpaceId();
        String user = request.getUserId() == null || request.getUserId().isBlank() ? "anonymous"
                : request.getUserId();
        return Map.of("tenant", tenant, "space", space, "user", user, "agent", "local",
                "conversation", request.getConversationId());
    }

    boolean hasValidResumeClaim(String parentTaskId, String batchId) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()) {
            return false;
        }
        return state.hasCoreResumeClaim(parentTaskId, batchId);
    }

    boolean isPreClaimedResume(ServeRequest request, String batchId) {
        if (request == null || request.getMetadata() == null || batchId == null || batchId.isBlank()) {
            return false;
        }
        String marker = stringValue(request.getMetadata().get(PRE_CLAIMED_METADATA_KEY));
        return batchId.equals(marker) && hasValidResumeClaim(parentTaskId(request), batchId);
    }

    private static Map<String, Object> copyMap(Map<?, ?> value) {
        Map<String, Object> result = new LinkedHashMap<>();
        value.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    static boolean isAsyncSnapshot(Map<?, ?> rawBatch) {
        if (rawBatch == null) {
            return false;
        }
        if (Boolean.TRUE.equals(rawBatch.get("asyncDelegation"))) {
            return true;
        }
        String state = stringValue(rawBatch.get("state"));
        if (RemoteInvocationBatch.SHADOW_STATE_WAITING_REMOTE.equals(state)
                || RemoteInvocationBatch.SHADOW_STATE_RESUMING.equals(state)) {
            return true;
        }
        if (rawBatch.get("executionRoundId") != null || rawBatch.get("resultReady") != null
                || rawBatch.get("roundExited") != null) {
            return true;
        }
        return rawBatch.get("members") instanceof List<?> members && members.stream().anyMatch(member ->
                member instanceof Map<?, ?> rawMember && isPendingMemberState(stringValue(rawMember.get("state"))));
    }

    private static boolean isPendingMemberState(String state) {
        return MemberState.DELEGATION_PENDING.name().equals(state) || "BUS_PENDING".equals(state);
    }

    private static boolean isResumingSnapshot(Map<?, ?> snapshot) {
        return RemoteInvocationBatch.SHADOW_STATE_RESUMING.equals(stringValue(snapshot.get("state")));
    }

    private static final class PendingAdvanceEntry {
        private final String parentTaskId;
        private final String batchId;
        private volatile String roundToken;
        private volatile long nextEligibleAt;
        private volatile int attempts;

        private PendingAdvanceEntry(String parentTaskId, String batchId, String roundToken) {
            this.parentTaskId = parentTaskId;
            this.batchId = batchId;
            this.roundToken = roundToken == null ? "" : roundToken;
        }
    }

    @FunctionalInterface
    interface ContinuationDispatcher {
        /**
         * Dispatches a continuation request with an optional response poll ticket.
         *
         * @param request continuation request
         * @param pollTicket response poll ticket, or {@code null} for no-permit paths
         */
        void accept(ServeRequest request, PollTicket pollTicket);
    }

    private enum AdvanceResult {
        NOT_ADVANCED, EARLY_RESULT, DISPATCHED, HANDED_OFF
    }

    private enum AdvanceOutcome {
        ADVANCED, NOT_READY, QUOTA_UNAVAILABLE
    }

    enum SinkFactKind {
        ACCEPTED, INPUT_REQUIRED, TERMINAL, FAILURE
    }

    enum SinkPostKind {
        NONE, PROJECT, ADVANCE
    }

    static final class CorrelationBinding {
        private final String correlationId;
        private final String parentTaskId;
        private final String batchId;
        private final String toolCallId;
        private final AtomicInteger backoffAttempts = new AtomicInteger();
        private volatile long nextEligibleAt;

        CorrelationBinding(String correlationId, String parentTaskId, String batchId, String toolCallId) {
            this.correlationId = correlationId;
            this.parentTaskId = parentTaskId;
            this.batchId = batchId;
            this.toolCallId = toolCallId;
        }

        String correlationId() {
            return correlationId;
        }

        String parentTaskId() {
            return parentTaskId;
        }

        String batchId() {
            return batchId;
        }

        String toolCallId() {
            return toolCallId;
        }
    }

    private record DeadlineExpiry(long nextDeadline, String advanceToken) {
    }

    record DeadlineRetry(long deadlineMillisEpoch, int attempt) {
    }

    record SinkFact(SinkFactKind kind, RemoteAsyncDelegationSink.AsyncAccepted accepted,
            RemoteAsyncDelegationSink.AsyncInputRequired input, RemoteAsyncDelegationSink.AsyncTerminalTask terminal,
            RemoteAsyncDelegationSink.AsyncFailure failure) {
    }

    record SinkPost(SinkPostKind kind, String parentTaskId, String batchId, String roundToken) {
        static SinkPost none() {
            return new SinkPost(SinkPostKind.NONE, "", "", "");
        }
    }

    private record PostHandling(boolean isDispatched, boolean isTicketHandled) {
    }

    record SinkOutcome(AsyncDelegationReceipt receipt, SinkPost post) {
    }

    record AdvanceDecision(boolean isEarlyReturn, boolean isResult, Optional<ServeRequest> request) {
        static AdvanceDecision early(boolean isResult) {
            return new AdvanceDecision(true, isResult, Optional.empty());
        }

        static AdvanceDecision continueWith(ServeRequest request) {
            return new AdvanceDecision(false, false, Optional.of(request));
        }
    }

    private record DrainHead(PendingInputNotification notification, boolean isClaimedByCurrentThread,
            PendingInputNotification cancelled, boolean isDone) {
        private static final DrainHead RETRY = new DrainHead(null, false, null, false);

        static DrainHead retry() {
            return RETRY;
        }

        boolean isRetry() {
            return this == RETRY;
        }

        static DrainHead done() {
            return new DrainHead(null, false, null, true);
        }

        static DrainHead cancelled(PendingInputNotification notification) {
            return new DrainHead(notification, false, notification, false);
        }

        static DrainHead claimed(PendingInputNotification notification) {
            return new DrainHead(notification, true, null, false);
        }

        static DrainHead waitFor(PendingInputNotification notification) {
            return new DrainHead(notification, false, null, false);
        }
    }

    static final class ParentInputNotificationQueue {
        private final Object lock = new Object();

        private final ArrayDeque<PendingInputNotification> notifications = new ArrayDeque<>();
    }

    static final class PendingInputNotification {
        private final String parentTaskId;

        private final String contextId;

        private final Message message;

        private final String batchId;

        private final String roundToken;

        /** Claimed and cancelled flags are guarded by the owning queue lock. */
        private boolean isClaimed;

        private boolean isCancelled;

        private final CompletableFuture<Void> published = new CompletableFuture<>();

        PendingInputNotification(String parentTaskId, String contextId, Message message, String batchId,
                String roundToken) {
            this.parentTaskId = parentTaskId;
            this.contextId = contextId;
            this.message = message;
            this.batchId = batchId;
            this.roundToken = roundToken;
        }

        String parentTaskId() {
            return parentTaskId;
        }

        String contextId() {
            return contextId;
        }

        Message message() {
            return message;
        }

        String batchId() {
            return batchId;
        }

        String roundToken() {
            return roundToken;
        }
    }

    static final class ParentGateStripe {
        private final ReentrantLock lock = new ReentrantLock(true);

        ParentPermit acquire() {
            lock.lock();
            return new ParentPermit(lock);
        }
    }

    static final class ParentPermit implements AsyncParentGate.Permit {
        private final ReentrantLock lock;

        private final AtomicBoolean closed = new AtomicBoolean();

        ParentPermit(ReentrantLock lock) {
            this.lock = lock;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                lock.unlock();
            }
        }
    }

    private final class MemberEventObserver implements EventObserver {
        private final RemoteInvocationBatch batch;

        private final Member member;

        private final boolean shouldProjectEvents;

        private boolean isDelegationPublished;

        private TaskState lastStatus;

        private List<Part<?>> lastStatusParts = List.of();

        private MemberEventObserver(RemoteInvocationBatch batch, Member member) {
            this.batch = batch;
            this.member = member;
            this.shouldProjectEvents = batch.request.isStream();
        }

        private synchronized boolean observeRemoteTask(String remoteTaskId) {
            if (state.isResolved(batch)) {
                return false;
            }
            if (remoteTaskId == null || remoteTaskId.isBlank()) {
                throw new IllegalArgumentException("RemoteAgentCaller event has a blank task id");
            }
            if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()
                    && !member.remoteTaskId.equals(remoteTaskId)) {
                throw new IllegalStateException("RemoteAgentCaller event task id does not match the call task id");
            }
            if (member.remoteTaskId == null || member.remoteTaskId.isBlank()) {
                state.captureRemoteTaskId(batch, member, remoteTaskId);
            }
            if (shouldProjectEvents && !isDelegationPublished) {
                publishDelegation(batch, member, remoteTaskId);
                isDelegationPublished = true;
            }
            return true;
        }

        @Override
        public synchronized void onStatus(TaskStatusUpdateEvent event) {
            if (!observeRemoteTask(event.taskId()) || !shouldProjectEvents || state.isResolved(batch)) {
                return;
            }
            TaskState currentStatus = event.status().state();
            List<Part<?>> parts = DefaultRemoteProjection.statusParts(event.status());
            if (lastStatus != null && (lastStatus.isFinal()
                    || currentStatus == lastStatus && parts.equals(lastStatusParts))) {
                return;
            }
            lastStatus = currentStatus;
            lastStatusParts = List.copyOf(parts);
            forwardRemoteEvent(batch, member, event);
        }

        @Override
        public synchronized void onArtifact(TaskArtifactUpdateEvent event) {
            if (!observeRemoteTask(event.taskId()) || !shouldProjectEvents || state.isResolved(batch)
                    || (lastStatus != null && lastStatus.isFinal())) {
                return;
            }
            forwardRemoteEvent(batch, member, event);
        }
    }

    private void publishDelegation(RemoteInvocationBatch batch, Member member, String remoteTaskId) {
        String text = member.message == null || member.message.isBlank()
                ? "任务已委派给 " + member.agentName
                : member.message;
        Artifact artifact = Artifact.builder().artifactId("delegation:" + batch.parentTaskId + ":" + remoteTaskId)
                .parts(new TextPart(text))
                .metadata(delegationMetadata(member.toolCallId, agentId, batch.parentTaskId,
                        member.agentName, remoteTaskId)).build();
        forwardRemoteEvent(batch, member, new TaskArtifactUpdateEvent(remoteTaskId, artifact,
                remoteContextId(batch, member), false, true, Map.of()));
    }

    private void forwardRemoteEvent(RemoteInvocationBatch batch, Member member, StreamingEventKind event) {
        Artifact projected = projectionHook.project(event,
                new RemoteProjectionContext(member.agentName, agentId, batch.parentTaskId, member.toolCallId));
        if (projected == null) {
            return;
        }
        TaskArtifactUpdateEvent update;
        if (event instanceof TaskArtifactUpdateEvent artifactEvent) {
            update = artifactEvent;
        } else if (event instanceof TaskStatusUpdateEvent statusEvent) {
            update = new TaskArtifactUpdateEvent(statusEvent.taskId(), projected, statusEvent.contextId(), false, true,
                    statusEvent.metadata());
        } else {
            return;
        }
        forwardRemoteArtifact(batch, update, projected);
    }

    private void forwardRemoteArtifact(RemoteInvocationBatch batch, TaskArtifactUpdateEvent update,
            Artifact projected) {
        try {
            batch.observer.onNext(new QueryChunk(QueryChunk.TYPE_REMOTE_AGENT_OUTPUT,
                    new TaskArtifactUpdateEvent(update.taskId(), projected, update.contextId(), update.append(),
                            update.lastChunk(), update.metadata())));
        } catch (IllegalStateException ex) {
            if (state.failBatch(batch)) {
                cancelQueuedExpiriesForBatch(batch);
                batch.completion.completeExceptionally(ex);
            }
        }
    }

    private static Map<String, Object> delegationMetadata(String toolCallId, String sourceAgentId,
            String sourceTaskId, String targetAgentId, String targetTaskId) {
        return Map.of(RemoteAgentCaller.AGENT_EVENT_METADATA,
                Map.of("type", "delegation", "toolCallId", toolCallId,
                        "source", agentRef(sourceAgentId, sourceTaskId),
                        "target", agentRef(targetAgentId, targetTaskId)));
    }

    private static Map<String, Object> agentRef(String agentId, String taskId) {
        return Map.of("agentId", agentId, "taskId", taskId);
    }

    private void startNextQueuedAfterReleasedSlot() {
        Dispatch dispatch = state.dispatchAfterSlotRelease();
        logExpiredInvocations(dispatch.expired());
        PendingInvocation next = dispatch.next();
        if (next != null) {
            logMemberState(next.batch(), next.member());
            start(next);
        }
    }

    private static void logMemberState(RemoteInvocationBatch batch, Member member) {
        long latencyMs = 0L;
        if (member.startedAt != null) {
            Instant end = member.completedAt != null ? member.completedAt : Instant.now();
            latencyMs = Math.max(0, Duration.between(member.startedAt, end).toMillis());
        }
        String target = member.agentName;
        log.info(
                "Remote invocation state parentTaskId={} conversationId={} batchId={} toolCallId={} "
                        + "remoteAgentId={} state={} latencyMs={}",
                batch.parentTaskId, batch.request.getConversationId(), batch.batchId, member.toolCallId, target,
                member.state, latencyMs);
    }

    boolean claimCoreResume(ServeRequest request, String batchId) {
        String parentTaskId = parentTaskId(request);
        return state.claimCoreResume(parentTaskId, batchId);
    }

    private void releaseCoreResumeClaim(String parentTaskId, String batchId) {
        if (batchId == null || batchId.isBlank()) {
            return;
        }
        state.releaseCoreResumeClaim(parentTaskId, batchId);
    }

    private static Map<String, Object> outboundMetadata(Map<String, Object> source) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (source != null) {
            source.forEach((key, value) -> {
                if (!RESERVED_METADATA.contains(key)) {
                    metadata.put(key, value);
                }
            });
        }
        return metadata;
    }

    private static void mergeAsyncOutboundMetadata(Map<String, Object> target, Map<String, Object> extra) {
        if (extra == null || extra.isEmpty()) {
            return;
        }
        extra.forEach((key, value) -> {
            if ("headers".equals(key)) {
                if (!(value instanceof Map<?, ?> memberHeaders)) {
                    return;
                }
                Map<String, Object> merged = new LinkedHashMap<>();
                memberHeaders.forEach((header, headerValue) ->
                        putHeaderIgnoreCase(merged, String.valueOf(header), headerValue));
                if (target.get("headers") instanceof Map<?, ?> currentHeaders) {
                    currentHeaders.forEach((header, headerValue) ->
                            putHeaderIgnoreCase(merged, String.valueOf(header), headerValue));
                }
                target.put("headers", merged);
            } else {
                target.put(key, value);
            }
        });
    }

    private static void putHeaderIgnoreCase(Map<String, Object> headers, String key, Object value) {
        headers.keySet().removeIf(existing -> existing.equalsIgnoreCase(key));
        headers.put(key, value);
    }

    private Object shadowLock(String shadowId) {
        return shadowLocks.get(Math.floorMod(shadowId.hashCode(), shadowLocks.size()));
    }

    private String shadowTaskId(String parentTaskId) {
        return SHADOW_PREFIX + agentId + ":" + parentTaskId;
    }

    private static String parentTaskId(ServeRequest request) {
        Object value = request.getMetadata().get(PARENT_TASK_ID);
        if (value instanceof String parentTaskId && !parentTaskId.isBlank()) {
            return parentTaskId;
        }
        return request.getConversationId();
    }

    private static Map<String, String> targetedInputs(ServeRequest request) {
        Object value = request.getMetadata().get(REMOTE_TOOL_INPUTS);
        if (!(value instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, String> inputs = new LinkedHashMap<>();
        map.forEach((key, input) -> inputs.put(String.valueOf(key), input == null ? "" : String.valueOf(input)));
        return inputs;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static Optional<String> optionalNonBlank(String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
    }

    private static String asyncIdempotencyKey(RemoteInvocationBatch batch, Member member) {
        String invocationId = member.invocationId == null ? "" : member.invocationId;
        return UUID.nameUUIDFromBytes((batch.batchId + ":" + member.toolCallId + ":" + invocationId)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static String remoteContextId(RemoteInvocationBatch batch, Member member) {
        String parentContextId = batch.request.getConversationId();
        if (parentContextId == null || parentContextId.isBlank()) {
            parentContextId = batch.parentTaskId;
        }
        if (batch.members.size() <= 1) {
            return parentContextId;
        }
        return parentContextId + "_" + batch.batchId + "_" + member.toolCallId;
    }

    /**
     * Result returned to the orchestrator after all currently runnable members settle.
     *
     * @param batchId           snapshot id, also stored on the shadow task
     * @param isReadyToResume   whether every member settled and the parent agent can resume
     * @param results           per-toolCallId tool results, populated when {@code isReadyToResume}
     * @param interrupt         input-required interrupt to forward to the client, populated otherwise
     * @param shouldResume      whether the parent agent should be re-invoked with the remote answers
     *                          as tool results ({@code true}, tool-call path) or whether the remote
     *                          answer is this layer's terminal output ({@code false}, intent-workflow
     *                          path). Defaults to {@code true} when the interrupt payload omits it.
     * @param parentParamsMetadata business metadata to restore when re-entering the local agent
     * @param responseMetadata successful remote-response metadata keyed by toolCallId, outside tool result text
     * @param parentModelName local model alias for this execution round; null means the deployment default
     */
    record BatchResolution(String batchId, boolean isReadyToResume, Map<String, Object> results,
            Map<String, Object> interrupt, boolean shouldResume, Map<String, Object> parentParamsMetadata,
            Map<String, Object> responseMetadata, String parentModelName) {
    }
}
