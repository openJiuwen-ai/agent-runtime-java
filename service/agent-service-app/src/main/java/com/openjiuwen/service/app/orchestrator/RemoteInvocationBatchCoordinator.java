/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.orchestrator;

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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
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

    private static final int SHADOW_LOCK_STRIPES = 64;

    private static final int PER_CORRELATION_LOCK_STRIPES = 64;

    private static final int PER_PARENT_LOCK_STRIPES = 64;

    private static final long DEFAULT_ASYNC_TIMEOUT_MS = 60_000L;

    private static final long DEADLINE_RETRY_INITIAL_DELAY_MS = 100L;

    private static final long DEADLINE_RETRY_MAX_DELAY_MS = 5_000L;

    private static final long INPUT_NOTIFICATION_WAIT_TIMEOUT_MS = 5_000L;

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

    private volatile boolean isAsyncDelegationEnabled;

    private volatile long asyncDeadlineTimeoutMs = DEFAULT_ASYNC_TIMEOUT_MS;

    private volatile LongSupplier deadlineClock = System::currentTimeMillis;

    private final TaskStore taskStore;

    private final RemoteAgentCaller client;

    private final String agentId;

    private final Duration queueTimeout;

    private final RemoteInvocationBatchMapper batchMapper;

    private final RemoteProjectionHook projectionHook;

    private final RemoteInvocationCoordinatorState state;

    private final Consumer<ServeRequest> continuation;

    private final BiConsumer<Task, Message> inputNotifier;

    private final RemoteInvocationDispatcher dispatcher;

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
     * @param inputNotifier optional parent input-required event notifier; null disables publication
     */
    RemoteInvocationBatchCoordinator(TaskStore taskStore, RemoteAgentCaller client, String agentId, int maxConcurrency,
            int maxQueueSize, long queueTimeoutSeconds, Consumer<ServeRequest> continuation,
            RemoteProjectionHook projectionHook, RemoteTaskResultHook taskResultHook,
            BiConsumer<Task, Message> inputNotifier) {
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
            BiConsumer<Task, Message> inputNotifier) {
        this.taskStore = taskStore;
        this.client = client;
        this.agentId = agentId;
        this.queueTimeout = dispatcher.queueTimeout();
        this.dispatcher = dispatcher;
        this.state = new RemoteInvocationCoordinatorState(dispatcher);
        this.continuation = continuation;
        this.projectionHook = projectionHook == null ? new DefaultRemoteProjection() : projectionHook;
        this.batchMapper = new RemoteInvocationBatchMapper(taskResultHook);
        this.inputNotifier = inputNotifier;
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
        long deadline = deadlineClock.getAsLong() + asyncDeadlineTimeoutMs;
        for (Member member : batch.members) {
            member.deadlineMillisEpoch = deadline;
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

        RemoteInvocationBatch batch;
        synchronized (shadowLock(shadowId)) {
            Optional<Map<?, ?>> latest = readBatchSnapshot(shadowId);
            if (latest.isEmpty()) {
                return missingBatch(targetedInputs);
            }
            Map<?, ?> snapshot = latest.get();
            String batchId = stringValue(snapshot.get("batchId"));
            String snapshotParentId = stringValue(snapshot.get("parentTaskId"));
            if ((!snapshotParentId.isBlank() && !snapshotParentId.equals(parentTaskId))
                    || !batchId.equals(stringValue(located.get().get("batchId")))) {
                return rejectResume("REMOTE_BATCH_PARENT_MISMATCH");
            }

            boolean isAsyncBatchSnapshot = isAsyncSnapshot(snapshot);
            if (isAsyncBatchSnapshot && !isControlledA2AContext(request)) {
                return Optional.empty();
            }
            if (isAsyncBatchSnapshot) {
                Optional<CompletableFuture<BatchResolution>> mismatch = validateAsyncSnapshot(snapshot, request,
                        parentTaskId, batchId);
                if (mismatch.isPresent()) {
                    return mismatch;
                }
            }
            boolean isReady = isReadySnapshot(snapshot)
                    || (isResumingSnapshot(snapshot) && hasValidResumeClaim(parentTaskId, batchId));
            batch = batchMapper.restore(snapshot, request, parentTaskId, new SerialQueryStreamObserver(observer));
            if (isReady) {
                return checkAndResumeReady(batch, parentTaskId, targetedInputs);
            }
            Optional<CompletableFuture<BatchResolution>> rejected = prepareWaitingBatch(batch, targetedInputs,
                    parentTaskId, request.lastUserQuery());
            if (rejected.isPresent()) {
                return rejected;
            }
        }
        batch.resumedMembers.values().forEach(member -> submit(new PendingInvocation(batch, member, this)));
        return Optional.of(batch.completion);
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
            Map<String, String> targetedInputs, String parentTaskId, String lastUserQuery) {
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
                rotateResumedMemberIdentity(batch, member);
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

    private void rotateResumedMemberIdentity(RemoteInvocationBatch batch, Member member) {
        String oldCorrelation = member.correlationId;
        if (oldCorrelation != null && !oldCorrelation.isBlank()) {
            correlationIndex.remove(oldCorrelation);
            member.previousCorrelationId = oldCorrelation;
        }
        String newCorrelation = UUID.randomUUID().toString();
        correlationIndex.put(newCorrelation,
                new CorrelationBinding(newCorrelation, batch.parentTaskId, batch.batchId, member.toolCallId));
        member.correlationId = newCorrelation;
        member.invocationId = UUID.randomUUID().toString();
        member.childInvocationId = UUID.randomUUID().toString();
        member.deadlineMillisEpoch = deadlineClock.getAsLong() + asyncDeadlineTimeoutMs;
        member.isCurrentInvocationAccepted = false;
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
            CompletableFuture.delayedExecutor(queueTimeout.toMillis(), TimeUnit.MILLISECONDS)
                    .execute(() -> expireQueued(invocation));
            return;
        }
        if (submission == Submission.OVERLOADED) {
            finishBatchIfSettled(invocation.batch());
        }
    }

    private void expireQueued(PendingInvocation invocation) {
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
        RemoteInvocationBatch batch = invocation.batch();
        if (!state.prepareStart(invocation)) {
            startNextQueuedAfterReleasedSlot();
            finishBatchIfSettled(batch);
            return;
        }
        Member member = invocation.member();
        Map<String, Object> metadata = outboundMetadata(batch.request.getMetadata());
        metadata.putAll(member.requestMetadata);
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
            if (member.deadlineMillisEpoch <= 0) {
                member.deadlineMillisEpoch = deadlineClock.getAsLong() + asyncDeadlineTimeoutMs;
            }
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
            metadata.put(RemoteInvocationBatchMapper.DEADLINE_METADATA_KEY, member.deadlineMillisEpoch);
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
        RemoteInvocationBatch batch = invocation.batch();
        Member member = invocation.member();
        InvocationCompletion completion = state.finishInvocation(invocation,
                () -> batchMapper.applyOutcome(member, outcome, error, batch.isAsyncDelegation));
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

    private void logExpiredInvocations(List<PendingInvocation> expired) {
        for (PendingInvocation candidate : expired) {
            if (candidate.owner() != this) {
                candidate.owner().logExpiredInvocations(List.of(candidate));
                continue;
            }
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
            synchronized (shadowLock(shadowId)) {
                if (!state.settle(batch)) {
                    return;
                }
                resolution = resolveSettledBatch(batch, shadowId);
            }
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

    private BatchResolution resolveSettledBatch(RemoteInvocationBatch batch, String shadowId) {
        if (batch.isAsyncDelegation) {
            mergeAsyncShadow(batch, shadowId);
            batch.isResultReady = isResultReady(batch);
            BatchResolution resolution = batchMapper.resolution(batch);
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
            return (isSameState && isSameResult) || hasSavedResult ? saved : local;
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
            removeAsyncBatch(parentTaskId, batchId);
        }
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
        try {
            removeAsyncBatch(parentTaskId, batchId);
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

    private void removeAsyncBatch(String parentTaskId, String batchId) {
        correlationIndex.values().removeIf(binding -> binding.parentTaskId().equals(parentTaskId)
                && binding.batchId().equals(batchId));
    }

    void enableAsyncDelegation(boolean isEnabled) {
        this.isAsyncDelegationEnabled = isEnabled;
    }

    void configureAsyncDeadlines(long responseTimeoutMs, LongSupplier clock) {
        if (responseTimeoutMs > 0) {
            this.asyncDeadlineTimeoutMs = responseTimeoutMs;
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
            CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS)
                    .execute(() -> expireDeadlines(parentTaskId, batchId, deadlineMillisEpoch));
        } catch (RejectedExecutionException ex) {
            rescheduleDeadlineAfterFailure(parentTaskId, batchId, key, deadlineMillisEpoch, ex);
        }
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
            CompletableFuture.delayedExecutor(delay, TimeUnit.MILLISECONDS)
                    .execute(() -> expireDeadlines(parentTaskId, batchId, expectedDeadlineMillisEpoch));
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
        scheduledDeadlines.remove(key, expectedDeadlineMillisEpoch);
        clearDeadlineRetry(key, expectedDeadlineMillisEpoch);
    }

    private void expireActiveMembers(RemoteInvocationBatch batch, long now) {
        for (Member member : batch.members) {
            if (!isActiveMemberState(member.state) || member.deadlineMillisEpoch <= 0
                    || member.deadlineMillisEpoch > now) {
                continue;
            }
            boolean isAccepted = member.isCurrentInvocationAccepted;
            String code = isAccepted ? "DEADLINE_EXPIRED" : "ACCEPTANCE_UNCONFIRMED";
            member.fail(MemberState.TIMED_OUT, code, isAccepted
                    ? "Remote invocation deadline expired; result unknown"
                    : "Remote invocation acceptance unconfirmed before deadline");
            Map<String, Object> fact = new LinkedHashMap<>(member.terminalFact == null ? Map.of()
                    : member.terminalFact);
            fact.put("reasonCode", code);
            fact.put("lastKnownStage", isAccepted ? "ACCEPTED" : "UNCONFIRMED");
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
        ReentrantLock correlationLock = perCorrelationLock(correlationId);
        correlationLock.lock();
        SinkOutcome outcome;
        try {
            CorrelationBinding binding = correlationIndex.get(correlationId);
            if (binding == null) {
                log.info("Unknown correlation for async sink fact correlationId={} reason=UNKNOWN_CORRELATION",
                        correlationId);
                return AsyncDelegationReceipt.UNKNOWN_CORRELATION;
            }
            outcome = applySinkUnderShadowLock(correlationId, binding, fact);
        } finally {
            correlationLock.unlock();
        }
        runPost(outcome.post());
        return outcome.receipt();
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
        if (fact.kind() == SinkFactKind.INPUT_REQUIRED && batch.isInputProjectionPending) {
            return new SinkPost(SinkPostKind.PROJECT, binding.parentTaskId(), binding.batchId(), "");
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
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()) {
            if (!member.remoteTaskId.equals(accepted.remoteTaskId())) {
                return AsyncDelegationReceipt.CONFLICT;
            }
            boolean isPreviouslyAccepted = member.isCurrentInvocationAccepted;
            member.isCurrentInvocationAccepted = true;
            return isPreviouslyAccepted ? AsyncDelegationReceipt.IDEMPOTENT : AsyncDelegationReceipt.PERSISTED;
        }
        try {
            batchMapper.applyAccepted(member, accepted);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isCurrentInvocationAccepted = true;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private AsyncDelegationReceipt applyInputRequiredFact(RemoteInvocationBatch batch, Member member,
            RemoteAsyncDelegationSink.AsyncInputRequired input) {
        if (member.state == MemberState.COMPLETED || member.state == MemberState.FAILED
                || member.state == MemberState.TIMED_OUT) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        if (member.remoteTaskId != null && !member.remoteTaskId.isBlank()
                && !member.remoteTaskId.equals(input.remoteTaskId())) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        if (member.state == MemberState.INPUT_REQUIRED && input.remoteTaskId().equals(member.remoteTaskId)) {
            boolean isPreviouslyAccepted = member.isCurrentInvocationAccepted;
            member.isCurrentInvocationAccepted = true;
            return isPreviouslyAccepted ? AsyncDelegationReceipt.IDEMPOTENT : AsyncDelegationReceipt.PERSISTED;
        }
        try {
            batchMapper.applyInputRequired(member, input);
        } catch (IllegalArgumentException ex) {
            return AsyncDelegationReceipt.CONFLICT;
        }
        member.isCurrentInvocationAccepted = true;
        batch.isInputProjectionPending = true;
        return AsyncDelegationReceipt.PERSISTED;
    }

    private AsyncDelegationReceipt applyTerminalFact(RemoteInvocationBatch batch, Member member,
            RemoteAsyncDelegationSink.AsyncTerminalTask terminal) {
        boolean isAlreadyTerminal = member.state == MemberState.COMPLETED || member.state == MemberState.FAILED
                || member.state == MemberState.TIMED_OUT;
        if (isAlreadyTerminal) {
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
        member.isInputProjectionPending = false;
        if (terminal.bodyState() == RemoteAsyncDelegationSink.BodyState.FACTS_ONLY) {
            int resultLength = member.result instanceof String text ? text.length() : 0;
            log.warn("Facts-only terminal task without full body parentTaskId={} batchId={} toolCallId={} "
                    + "correlationId={} remoteTaskId={} terminalState={} resultLength={}", batch.parentTaskId,
                    batch.batchId, member.toolCallId, terminal.correlationId(), terminal.remoteTaskId(),
                    terminal.terminalState(), resultLength);
        }
        return AsyncDelegationReceipt.PERSISTED;
    }

    private AsyncDelegationReceipt applyFailureFact(Member member, RemoteAsyncDelegationSink.AsyncFailure failure) {
        boolean isAlreadyTerminal = member.state == MemberState.COMPLETED || member.state == MemberState.FAILED
                || member.state == MemberState.TIMED_OUT;
        if (isAlreadyTerminal) {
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
        tryAdvance(parentTaskId, batchId, roundToken);
        return true;
    }

    boolean tryAdvance(String parentTaskId, String batchId, String roundToken) {
        if (parentTaskId == null || parentTaskId.isBlank() || batchId == null || batchId.isBlank()
                || roundToken == null || roundToken.isBlank()) {
            return false;
        }
        AdvanceDecision decision;
        try {
            decision = prepareAdvance(parentTaskId, batchId, roundToken);
        } finally {
            // Unified exit after prepareAdvance: drain any persisted-but-unpublished input-required
            // notification before early return or continuation dispatch, so the input-required event
            // is ordered ahead of the resumed round events.
            drainPendingInputNotificationSafely(parentTaskId);
        }
        if (decision.isEarlyReturn()) {
            return decision.isResult();
        }
        try {
            continuation.accept(decision.request().get());
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Continuation dispatch failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            releasePreClaimedResume(parentTaskId, batchId, roundToken);
            return false;
        }
        return hasValidResumeClaim(parentTaskId, batchId);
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
                boolean isResultReady = batch.isResultReady && batch.isRoundExited;
                boolean isInputPending = batch.isInputProjectionPending;
                if (!isResultReady && !isInputPending) {
                    return AdvanceDecision.early(false);
                }
                if (isInputPending) {
                    boolean isProjected = projectInputInline(batch, parentTaskId);
                    if (isProjected) {
                        saveShadow(batch, asyncShadowState(batch));
                    }
                    if (!isResultReady) {
                        return AdvanceDecision.early(isProjected);
                    }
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
                if (roundToken != null && !roundToken.isBlank() && !roundToken.equals(batch.executionRoundId)) {
                    return false;
                }
                if (!batch.isResuming) {
                    return false;
                }
                batch.isResuming = false;
                releaseCoreResumeClaim(parentTaskId, batchId);
                saveShadow(batch, asyncShadowState(batch));
                return true;
            }
        } catch (A2AError | IllegalStateException | IllegalArgumentException | UnsupportedOperationException
                | TaskStoreException ex) {
            log.warn("Release pre-claimed resume failed parentTaskId={} batchId={}", parentTaskId, batchId, ex);
            return false;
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
        try {
            taskStore.save(updated, true);
        } catch (TaskStoreException | IllegalStateException | IllegalArgumentException ex) {
            return false;
        }
        pending.forEach(member -> member.isInputProjectionPending = false);
        batch.isInputProjectionPending = false;
        // Registered inside the caller's parent gate + shadow lock only after the parent task
        // projection was actually persisted. The empty-pending early return above clears the flag
        // without saving and therefore does not publish.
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
            publishClaimedNotification(parentTaskId, queue, head.notification());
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
                return DrainHead.done();
            }
            if (head.isCancelled) {
                queue.notifications.pollFirst();
                if (queue.notifications.isEmpty()) {
                    pendingInputNotifications.remove(parentTaskId, queue);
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

    private void publishClaimedNotification(String parentTaskId, ParentInputNotificationQueue queue,
            PendingInputNotification notification) {
        try {
            publishPendingInputNotification(queue, notification);
        } finally {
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

    private void publishPendingInputNotification(ParentInputNotificationQueue queue,
            PendingInputNotification notification) {
        BiConsumer<Task, Message> notifier = inputNotifier;
        if (notifier == null) {
            return;
        }
        synchronized (queue.lock) {
            if (notification.isCancelled) {
                return;
            }
        }
        Task parent;
        try {
            parent = taskStore.get(notification.parentTaskId());
        } catch (RuntimeException ex) {
            log.warn("Input-required notification parent read failed parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId(), ex);
            parent = null;
        }
        if (parent == null) {
            parent = Task.builder().id(notification.parentTaskId()).contextId(notification.contextId()).build();
        }
        if (parent.status() != null && parent.status().state() != null
                && parent.status().state().isFinal()) {
            log.debug("Skipping stale input-required notification for terminal parent parentTaskId={} batchId={}",
                    notification.parentTaskId(), notification.batchId());
            return;
        }
        synchronized (queue.lock) {
            if (notification.isCancelled) {
                return;
            }
        }
        try {
            notifier.accept(parent, notification.message());
        } catch (RuntimeException ex) {
            log.warn("Input-required notification failed parentTaskId={} batchId={}", notification.parentTaskId(),
                    notification.batchId(), ex);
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

    enum SinkFactKind {
        ACCEPTED, INPUT_REQUIRED, TERMINAL, FAILURE
    }

    enum SinkPostKind {
        NONE, PROJECT, ADVANCE
    }

    record CorrelationBinding(String correlationId, String parentTaskId, String batchId, String toolCallId) {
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
