/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.goal.GoalStatus;
import com.openjiuwen.service.spec.engine.Clarification;

import com.openjiuwen.service.spec.engine.ContentPart;
import com.openjiuwen.service.spec.engine.GoalExecutionView;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.Trigger;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.engine.WaitReason;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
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
    private volatile List<ContentPart> lastUserInput = List.of();
    private volatile Map<String, Object> lastUserMetadata = Map.of();
    private volatile String lastQuestion;
    private volatile String currentMessageId;
    private boolean streaming;
    private volatile Clarification clarification;
    private volatile String clarifiedInput;
    private boolean creationPending;
    private volatile GoalStatus announcedStatus;
    private volatile Object goalToken;
    private volatile boolean instancePrepared;

    /** Whether the shared part of the session was handed to the agent with the first run of the goal. */
    private volatile boolean sharedPartHanded;

    /** Whether the agent put the goal aside with the run that ended last; cleared when a run starts. */
    private volatile boolean putAside;
    private volatile boolean cancelled;
    private volatile boolean closed;
    private String lastRunId;
    private int runCounter;
    private boolean executing;

    GoalRecord(String goalId, String runIdForRunWithoutGoal, String sessionId, String agentId, TrustedSubject subject,
            Instant firstRunAt) {
        this.goalId = goalId;
        this.runIdForRunWithoutGoal = runIdForRunWithoutGoal;
        this.sessionId = sessionId;
        this.agentId = agentId;
        this.subject = subject;
        this.firstRunAt = firstRunAt;
        this.events = new EventLog(goalId, this::isClosed);
    }

    /** Creates the record of a goal. */
    static GoalRecord forGoal(String goalId, String sessionId, String agentId, TrustedSubject subject, Instant now) {
        return new GoalRecord(goalId, null, sessionId, agentId, subject, now);
    }

    /** Creates the record of a run that has no goal. */
    static GoalRecord forRun(String runId, String sessionId, String agentId, TrustedSubject subject, Instant now) {
        return new GoalRecord(null, runId, sessionId, agentId, subject, now);
    }

    String goalId() {
        return goalId;
    }

    boolean hasGoal() {
        return goalId != null;
    }

    /** The identifier used to address the record: the goal identifier, or the run identifier. */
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

    /** The content of the last input the user made for this goal. */
    List<ContentPart> lastUserInput() {
        return lastUserInput;
    }

    /** The metadata of the last input the user made, such as the body and headers of the request. */
    Map<String, Object> lastUserMetadata() {
        return lastUserMetadata;
    }

    EventLog events() {
        return events;
    }

    /** What the goal last asked the user; {@code null} when it asks nothing. */
    String lastQuestion() {
        return lastQuestion;
    }

    void setLastQuestion(String question) {
        lastQuestion = question;
    }

    /** The question to the user that this record carries instead of a run; {@code null} for a normal record. */
    /** The state of the goal that was last told to the protocols; {@code null} when none was. */
    GoalStatus announcedStatus() {
        return announcedStatus;
    }

    void setAnnouncedStatus(GoalStatus status) {
        announcedStatus = status;
    }

    /** Lets go of what only a running goal needs. The history and the events of the record stay. */
    void release() {
        inputs.clear();
        goalToken = null;
        lastUserInput = List.of();
        lastUserMetadata = Map.of();
        lastQuestion = null;
        waitingFor = null;
        remoteAwaitingAnswer = null;
    }

    /** Marks the goal as created but not yet told to the protocols. */
    void markCreated() {
        creationPending = true;
    }

    /** Takes the mark that the creation of the goal is still to be told. */
    synchronized boolean takeCreationPending() {
        boolean pending = creationPending;
        creationPending = false;
        return pending;
    }

    Clarification clarification() {
        return clarification;
    }

    /** The input the agent could not place; it belongs to the goal the user chooses. */
    String clarifiedInput() {
        return clarifiedInput;
    }

    void setClarifiedInput(String text) {
        clarifiedInput = text;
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

    /** Identifier of the remote operation for which the goal waits for a user answer; may be null. */
    String remoteAwaitingAnswer() {
        return remoteAwaitingAnswer;
    }

    void setRemoteAwaitingAnswer(String operationId) {
        this.remoteAwaitingAnswer = operationId;
    }

    Object goalToken() {
        return goalToken;
    }

    void setGoalToken(Object goalToken) {
        this.goalToken = goalToken;
    }

    boolean isInstancePrepared() {
        return instancePrepared;
    }

    /** Whether the agent put the goal aside and no run has started since. */
    boolean isSharedPartHanded() {
        return sharedPartHanded;
    }

    void setSharedPartHanded(boolean value) {
        sharedPartHanded = value;
    }

    boolean isPutAside() {
        return putAside;
    }

    void setPutAside(boolean value) {
        putAside = value;
    }

    void setInstancePrepared(boolean instancePrepared) {
        this.instancePrepared = instancePrepared;
    }

    boolean isCancelled() {
        return cancelled;
    }

    void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    boolean isClosed() {
        return closed;
    }

    void setClosed(boolean closed) {
        this.closed = closed;
    }

    /** The identifier of the run that is in progress, or of the most recent one. */
    String currentRunId() {
        synchronized (this) {
            if (!hasGoal()) {
                return id();
            }
            return lastRunId == null ? id() + "-run-0" : lastRunId;
        }
    }

    /** Allocates the identifier of the next run. */
    String newRunId() {
        synchronized (this) {
            lastRunId = hasGoal() ? id() + "-run-" + ++runCounter : id();
            return lastRunId;
        }
    }

    String currentMessageId() {
        return currentMessageId;
    }

    synchronized boolean claimStream() {
        // A non-streaming submission can already have published its question while
        // the worker is still unwinding. Its answer can be queued immediately.
        if (streaming || !inputs.isEmpty() || (executing && waitingFor != WaitReason.USER_INPUT)) {
            return false;
        }
        streaming = true;
        return true;
    }

    synchronized void releaseStream() {
        streaming = false;
    }

    /**
     * Adds an input to the queue.
     *
     * @param message the input
     * @return {@code true} when no run is in progress and a run should therefore be started
     */
    synchronized boolean offer(InboundMessage message) {
        if (currentMessageId == null) {
            currentMessageId = message.messageId();
        }
        inputs.addLast(message);
        return !executing;
    }

    /**
     * Takes the oldest input that was not processed yet.
     *
     * @return the input, or {@code null} when there is none
     */
    synchronized InboundMessage poll() {
        InboundMessage next = inputs.pollFirst();
        if (next != null) {
            currentMessageId = next.messageId();
            // A queued follow-up must not replace the input used by an in-flight remote call.
            if (next.trigger() == Trigger.USER_INPUT) {
                lastUserInput = next.content();
                lastUserMetadata = next.metadata();
            }
        }
        return next;
    }

    /**
     * Marks the record as executing.
     *
     * @return {@code false} when another thread did it first, in which case the caller must not
     *     run
     */
    synchronized boolean beginExecution() {
        if (executing) {
            return false;
        }
        executing = true;
        return true;
    }

    synchronized void endExecution() {
        executing = false;
    }

    /**
     * Whether a run is in progress.
     *
     * @return {@code true} while the agent is being called
     */
    synchronized boolean isExecuting() {
        return executing;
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
    GoalExecutionView view() {
        boolean running;
        synchronized (this) {
            running = executing;
        }
        return new GoalExecutionView(id(), sessionId, agentId, running, running ? null : waitingFor,
                hasPendingInput(), firstRunAt);
    }

    /**
     * Whether the goal can still run.
     *
     * @return {@code false} when the goal is closed
     */
    boolean isOpen() {
        return !closed;
    }

    Optional<Object> token() {
        return Optional.ofNullable(goalToken);
    }
}
