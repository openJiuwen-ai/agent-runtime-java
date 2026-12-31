/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.Clarification;
import com.openjiuwen.service.spec.engine.ControlAction;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.engine.WaitReason;
import com.openjiuwen.service.spec.goal.GoalContext;
import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.goal.GoalSuspendReason;
import com.openjiuwen.service.spec.goal.GoalWaitReason;
import com.openjiuwen.service.spec.spi.AgentHandler;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * What the runtime engine records about one goal, or about one run that has no goal.
 *
 * <p>The queue of inputs and the flag that says whether a run is in progress are guarded by this
 * object's monitor, so that starting a run and adding an input never miss each other. The other
 * fields are volatile.
 *
 * @since 0.1.6
 */
final class GoalRecord {
    private final String goalId;
    private final String runIdForRunWithoutGoal;
    private final String sessionId;
    private final String agentId;
    private final TrustedSubject subject;
    private final Instant firstRunAt;
    private final EventLog events;
    private final Deque<InboundMessage> inputs = new ArrayDeque<>();

    private volatile WaitReason waitingFor;
    private volatile String remoteAwaitingAnswer;
    private String operationId;

    // The request that actually dispatched the operation, never a later pause or resume.
    private volatile InboundMessage remoteOrigin;
    private InboundMessage parkedResult;
    private Object remoteQuestion;
    private volatile String lastQuestion;
    private volatile Clarification clarification;
    private boolean isCreationPending;

    private volatile State state;
    private AgentHandler handler;

    /** Whether the shared part of the session was handed to the agent with the first run of the goal. */
    private volatile boolean isSharedPartHanded;

    private volatile boolean isCancelled;

    // A final commit stops admission. The scheduler owns the last turn and releases resources.
    private volatile boolean isClosing;
    private volatile boolean isClosed;
    private String lastRunId;
    private int runCounter;
    private boolean isExecuting;
    private boolean isStreaming;
    private volatile String currentMessageId;

    GoalRecord(String goalId, String runIdForRunWithoutGoal, String sessionId, String agentId, TrustedSubject subject,
            Instant firstRunAt) {
        this.goalId = goalId;
        this.runIdForRunWithoutGoal = runIdForRunWithoutGoal;
        this.sessionId = sessionId;
        this.agentId = agentId;
        this.subject = subject;
        this.firstRunAt = firstRunAt;
        this.events = new EventLog(goalId);
    }

    private record State(GoalStatus status, GoalWaitReason waiting, GoalSuspendReason suspended) {
    }

    /**
     * Creates the record of a goal.
     *
     * @param goalId identifier of the goal
     * @param sessionId identifier of the conversation
     * @param agentId identifier of the addressed agent
     * @param subject authenticated caller
     * @param now time the execution record was created
     * @return execution record associated with the goal
     */
    static GoalRecord forGoal(String goalId, String sessionId, String agentId, TrustedSubject subject, Instant now) {
        return new GoalRecord(goalId, null, sessionId, agentId, subject, now);
    }

    /**
     * Creates the record of a run that has no goal.
     *
     * @param runId identifier of the standalone run
     * @param sessionId identifier of the conversation
     * @param agentId identifier of the addressed agent
     * @param subject authenticated caller
     * @param now time the execution record was created
     * @return execution record for a standalone run
     */
    static GoalRecord forRun(String runId, String sessionId, String agentId, TrustedSubject subject, Instant now) {
        return new GoalRecord(null, runId, sessionId, agentId, subject, now);
    }

    String goalId() {
        return goalId;
    }

    boolean hasGoal() {
        return goalId != null;
    }

    /**
     * The identifier used to address the record: the goal identifier, or the run identifier.
     *
     * @return goal identifier or, for a standalone run, its run identifier
     */
    String id() {
        return goalId == null ? runIdForRunWithoutGoal : goalId;
    }

    String sessionId() {
        return sessionId;
    }

    String agentId() {
        return agentId;
    }

    TrustedSubject subject() {
        return subject;
    }

    Instant firstRunAt() {
        return firstRunAt;
    }

    String operationId() {
        return operationId;
    }

    void setOperationId(String operationId) {
        this.operationId = operationId;
    }

    InboundMessage remoteOrigin() {
        return remoteOrigin;
    }

    void setRemoteOrigin(InboundMessage origin) {
        remoteOrigin = origin;
        operationId = null;
        remoteQuestion = null;
        parkedResult = null;
    }

    /**
     * Keep the remote request content but return its next public response to the answering turn.
     *
     * @param messageId identifier of the input message
     */
    void replyToRemote(String messageId) {
        InboundMessage origin = remoteOrigin;
        remoteOrigin = new InboundMessage(origin.agentId(), origin.sessionId(), messageId, origin.subject(),
                origin.content(), origin.target(), origin.trigger(), origin.metadata());
    }

    Object remoteQuestion() {
        return remoteQuestion;
    }

    void setRemoteQuestion(Object question) {
        remoteQuestion = question;
    }

    InboundMessage takeParkedResult() {
        InboundMessage result = parkedResult;
        parkedResult = null;
        return result;
    }

    void parkResult(InboundMessage input) {
        parkedResult = input;
    }

    EventLog events() {
        return events;
    }

    /**
     * What the goal last asked the user; {@code null} when it asks nothing.
     *
     * @return last outstanding question, or {@code null} if none
     */
    String lastQuestion() {
        return lastQuestion;
    }

    void setLastQuestion(String question) {
        lastQuestion = question;
    }

    /** The question to the user that this record carries instead of a run; {@code null} for a normal record. */

    /**
     * Both commit notifications and run-boundary snapshots pass through the same transition.
     *
     * @param context latest snapshot of the goal
     * @return whether the observed goal state changed
     */
    synchronized boolean observe(GoalContext context) {
        State next = new State(context.getStatus(), context.getWaitReason(), context.getSuspendReason());
        if (next.equals(state)) {
            return false;
        }
        state = next;
        return true;
    }

    /**
     * Lets go of what only a running goal needs. The history and the events of the record stay.
     */
    synchronized void release() {
        inputs.clear();
        setRemoteOrigin(null);
        lastQuestion = null;
        waitingFor = null;
        remoteAwaitingAnswer = null;
    }

    /**
     * Marks the goal as created but not yet told to the protocols.
     */
    void markCreated() {
        isCreationPending = true;
    }

    /**
     * Takes the mark that the creation of the goal is still to be told.
     *
     * @return whether a creation notification was pending before this call
     */
    synchronized boolean takeCreationPending() {
        boolean isPending = isCreationPending;
        isCreationPending = false;
        return isPending;
    }

    Clarification clarification() {
        return clarification;
    }

    void setClarification(Clarification question) {
        clarification = question;
    }

    WaitReason waitingFor() {
        return waitingFor;
    }

    void setWaitingFor(WaitReason waitingFor) {
        this.waitingFor = waitingFor;
    }

    /**
     * Identifier of the remote operation for which the goal waits for a user answer; may be null.
     *
     * @return operation awaiting the reply, or {@code null} if none
     */
    String remoteAwaitingAnswer() {
        return remoteAwaitingAnswer;
    }

    void setRemoteAwaitingAnswer(String operationId) {
        this.remoteAwaitingAnswer = operationId;
    }

    /**
     * Accessed only by the worker holding this goal's execution slot.
     *
     * @return handler held by the current worker, if initialized
     */
    AgentHandler handler() {
        return handler;
    }

    void setHandler(AgentHandler handler) {
        this.handler = handler;
    }

    boolean isSharedPartHanded() {
        return isSharedPartHanded;
    }

    void setSharedPartHanded(boolean isHanded) {
        isSharedPartHanded = isHanded;
    }

    boolean isPutAside() {
        State current = state;
        return current != null && current.status() == GoalStatus.SUSPENDED;
    }

    boolean isCancelled() {
        return isCancelled;
    }

    synchronized void cancelCurrentRun() {
        if (isExecuting) {
            isCancelled = true;
        }
    }

    /**
     * Only an idle goal needs a new scheduling grant to finish closing.
     *
     * @return whether closing needs a new scheduling grant
     */
    synchronized boolean requestClose() {
        if (isClosing || isClosed) {
            return false;
        }
        isClosing = true;
        return isIdle();
    }

    synchronized void closeAdmission() {
        isClosed = true;
    }

    synchronized List<InboundMessage> drainPending() {
        var pending = List.copyOf(inputs);
        inputs.clear();
        return pending;
    }

    String currentMessageId() {
        return currentMessageId;
    }

    synchronized boolean claimStream(boolean isControl) {
        // Controls can interrupt a non-streaming run. A remote question published just
        // before its answer is processed first on the same goal queue.
        boolean isPendingQuestion = remoteAwaitingAnswer() != null && inputs.size() == 1
                && inputs.getFirst().trigger() == Trigger.EXTERNAL_RESULT;
        if (isStreaming || (!isControl && !isPendingQuestion && (!inputs.isEmpty() || isExecuting
                && waitingFor == null))) {
            return false;
        }
        isStreaming = true;
        return true;
    }

    synchronized void releaseStream() {
        isStreaming = false;
    }

    /**
     * The identifier of the run that is in progress, or of the most recent one.
     *
     * @return current or most recent run identifier
     */
    String currentRunId() {
        synchronized (this) {
            if (!hasGoal()) {
                return id();
            }
            return lastRunId == null ? id() + "-run-0" : lastRunId;
        }
    }

    /**
     * Allocates the identifier of the next run.
     *
     * @return identifier allocated for the next run
     */
    String newRunId() {
        synchronized (this) {
            lastRunId = hasGoal() ? id() + "-run-" + ++runCounter : id();
            return lastRunId;
        }
    }

    /**
     * Adds an input to the queue.
     *
     * @param message the input
     * @return {@code true} if this input makes an idle goal ready for scheduling
     */
    synchronized boolean offer(InboundMessage message) {
        if (!isOpen()) {
            if (message.trigger() == Trigger.EXTERNAL_RESULT) {
                return false;
            }
            throw new EngineRequestException(RuntimeError.of(
                    RuntimeErrorCode.GOAL_CLOSED, "the goal has closed"));
        }
        if (message.trigger() == Trigger.CONTROL && isExecuting
                && !ControlAction.RESUME_GOAL.name().equals(message.metadata().get(Requests.KEY_CONTROL))) {
            // Cooperatively end the current call. The handler processes the command at the
            // next safe boundary, never on the admission thread.
            isCancelled = true;
        }
        if (inputs.isEmpty() && !isExecuting) {
            currentMessageId = message.messageId();
        }
        inputs.addLast(message);
        return !isExecuting && inputs.size() == 1;
    }

    /**
     * A closing goal receives a cleanup turn without consuming any remaining input.
     *
     * @return input to process, or empty for a cleanup turn
     */
    synchronized Optional<InboundMessage> beginExecution() {
        isCancelled = false;
        isExecuting = true;
        if (isClosing) {
            return Optional.empty();
        }
        InboundMessage input = inputs.removeFirst();
        currentMessageId = input.messageId();
        return Optional.of(input);
    }

    /**
     * Hand off to the next turn atomically with respect to incoming messages.
     *
     * @return whether another turn is needed for input or cleanup
     */
    synchronized boolean endExecution() {
        isExecuting = false;
        return !isClosed && (isClosing || !inputs.isEmpty());
    }

    /**
     * Whether a run is in progress.
     *
     * @return {@code true} while the agent is being called
     */
    synchronized boolean isExecuting() {
        return isExecuting;
    }

    /**
     * Whether inputs arrived that were not given to the agent yet.
     *
     * @return {@code true} when at least one input is queued
     */
    synchronized boolean hasPendingInput() {
        return !inputs.isEmpty();
    }

    /**
     * Returns the execution of the goal as the engine sees it.
     *
     * @return the view
     */
    synchronized GoalExecutionView view() {
        return new GoalExecutionView(id(), sessionId, agentId, isExecuting, isExecuting ? null : waitingFor,
                !inputs.isEmpty(), firstRunAt);
    }

    synchronized boolean isIdle() {
        return !isExecuting && inputs.isEmpty();
    }

    /**
     * Whether the goal can still run.
     *
     * @return {@code false} when the goal is closed
     */
    boolean isOpen() {
        return !isClosing && !isClosed;
    }
}
