/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.service.spec.engine.RemoteCall;
import com.openjiuwen.service.spec.engine.RemoteCallRequest;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.RemoteResult;
import com.openjiuwen.service.spec.engine.TrustedSubject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Calls remote capabilities for goals and routes the results back.
 *
 * <p>The engine never waits for a remote capability on a thread. It starts the calls and returns;
 * each result arrives later on another thread and wakes the goal when it is its turn.
 *
 * <p>Every goal has at most one remote operation waiting for the user at a time, because an answer
 * of the user could not be told apart otherwise. When a goal closes, its remote operations are
 * dropped.
 *
 * @since 0.1.6
 */
final class RemoteCoordinator {
    /** Why a call counts as failed while another remote capability of the goal asks the user. */
    static final String ONLY_ONE_QUESTION = "another remote capability of this goal is waiting for the user";

    /** What a failed remote call says when no reason is known. */
    static final String NO_REASON = "the remote call failed";

    private static final Logger log = LoggerFactory.getLogger(RemoteCoordinator.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RemoteInvoker remote;
    private final Listener listener;
    private final ConcurrentMap<String, Operation> operationById = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Batch> batchByGoal = new ConcurrentHashMap<>();

    RemoteCoordinator(RemoteInvoker remote, Listener listener) {
        this.remote = remote;
        this.listener = listener;
    }

    /** Keeps response fields separate from tool text while the input waits in the goal queue. */
    record Results(Map<String, String> text, Map<String, Object> responseMetadata) {
    }

    /** Receives what the coordinator cannot handle by itself. */
    interface Listener {
        /**
         * Called when every remote call of a run is settled.
         *
         * @param goal the goal
         * @param results text and response metadata keyed by tool call identifier
         * @param isFailed whether at least one call failed
         */
        void onResults(GoalRecord goal, Results results, boolean isFailed);

        /**
         * Called when a remote capability asks the user to answer.
         *
         * @param goal the goal
         * @param operationId identifier of the operation that asked
         * @param question the question
         */
        void onQuestion(GoalRecord goal, String operationId, Object question);
    }

    /** The remote calls of one run, settled together. */
    private static final class Batch {
        private final GoalRecord goal;
        private final Map<String, String> operationByToolCall = new LinkedHashMap<>();
        private final Map<String, String> resultsByToolCall = new LinkedHashMap<>();
        private final Map<String, Object> metadataByToolCall = new LinkedHashMap<>();
        private boolean isFailed;
        private boolean isReported;

        private Batch(GoalRecord record) {
            goal = record;
        }

        private synchronized boolean isSettled() {
            return resultsByToolCall.size() == operationByToolCall.size();
        }

        private synchronized void settle(String toolCallId, String result, boolean isCallFailed) {
            resultsByToolCall.put(toolCallId, result);
            isFailed |= isCallFailed;
        }

        /**
         * Marks the batch as reported when every call is settled; {@code false} when it is not or was already.
         *
         * @return whether this call claimed the settled batch for reporting
         */
        private synchronized boolean takeReported() {
            if (!isSettled() || isReported) {
                return false;
            }
            isReported = true;
            return true;
        }
    }

    /** One remote operation and what waits for it. */
    private record Operation(String toolCallId, Batch batch) {
    }

    /**
     * Starts the remote calls an agent asked for.
     *
     * @param goal the goal on whose behalf the calls are made
     * @param requests the remote calls the agent asked for
     * @param subject identity on whose behalf the calls are made
     */
    void start(GoalRecord goal, List<RemoteCallRequest> requests, TrustedSubject subject) {
        Batch batch = new Batch(goal);
        Map<String, RemoteCall> calls = new LinkedHashMap<>();
        // Every call is registered before the first one is started, so that a call which
        // settles at once does not make the batch look complete.
        for (RemoteCallRequest request : requests) {
            String operationId = "op-" + UUID.randomUUID();
            batch.operationByToolCall.put(request.toolCallId(), operationId);
            operationById.put(operationId, new Operation(request.toolCallId(), batch));
            calls.put(operationId, new RemoteCall(goal.goalId(), goal.currentRunId(), operationId,
                    request.capability(), request.request(), subject));
        }
        if (calls.size() == 1) {
            goal.setOperationId(calls.keySet().iterator().next());
        }
        batchByGoal.put(goal.goalId(), batch);
        calls.forEach((operationId, call) -> remote.invoke(call).subscribe(result -> settle(operationId, result),
                error -> settle(operationId, failed(operationId, error))));
        finishIfSettled(batch);
    }

    /**
     * Hands in the result of a remote operation that arrived through a callback.
     *
     * @param result the result
     * @return {@code true} when a goal was waiting for the operation
     */
    boolean deliver(RemoteResult result) {
        return settle(result.operationId(), result);
    }

    /**
     * Forwards the answer of a user to the remote capability that asked.
     *
     * @param goal the goal
     * @param answer the answer
     */
    void reply(GoalRecord goal, Object answer) {
        String operationId = goal.remoteAwaitingAnswer();
        if (operationId == null) {
            return;
        }
        goal.setRemoteAwaitingAnswer(null);
        remote.reply(operationId, answer).subscribe(result -> settle(operationId, result),
                error -> settle(operationId, failed(operationId, error)));
    }

    boolean onlyQuestion(GoalRecord goal) {
        Batch batch = batchByGoal.get(goal.goalId());
        return batch != null && batch.operationByToolCall.size() == 1 && goal.remoteAwaitingAnswer() != null;
    }

    /**
     * Drops every operation that is open for a goal, for example because the goal closed. A batch
     * whose calls are all dropped is not reported: nobody waits for its results.
     *
     * @param goalId goal identifier
     */
    void cancelGoal(String goalId) {
        Batch batch = batchByGoal.remove(goalId);
        if (batch == null) {
            return;
        }
        for (String operationId : List.copyOf(batch.operationByToolCall.values())) {
            operationById.remove(operationId);
            remote.cancel(operationId).subscribe();
        }
        // The operation index is immutable once published to callback threads.
        batch.goal.setRemoteAwaitingAnswer(null);
    }

    private boolean settle(String operationId, RemoteResult result) {
        Operation operation = operationById.get(operationId);
        if (operation == null) {
            log.warn("Remote result arrived twice or late operationId={}", operationId);
            return false;
        }
        Batch batch = operation.batch();
        synchronized (batch) {
            if (batchByGoal.get(batch.goal.goalId()) != batch
                    || batch.resultsByToolCall.containsKey(operation.toolCallId())
                    || (result.outcome() == RemoteOutcome.INPUT_REQUIRED
                    && operationId.equals(batch.goal.remoteAwaitingAnswer()))) {
                return false;
            }
            settleOperation(operationId, result, operation, batch);
        }
        finishIfSettled(batch);
        return true;
    }

    private void settleOperation(String operationId, RemoteResult result, Operation operation, Batch batch) {
        switch (result.outcome()) {
            case COMPLETED -> {
                batch.settle(operation.toolCallId(), textOf(result.result()), false);
                if (!result.responseMetadata().isEmpty()) {
                    batch.metadataByToolCall.put(operation.toolCallId(), result.responseMetadata());
                }
            }
            case FAILED -> batch.settle(operation.toolCallId(),
                    failedResult(result.result() == null ? NO_REASON : textOf(result.result())), true);
            case INPUT_REQUIRED -> {
                if (!ask(batch.goal, operationId, result.question())) {
                    // Another capability of the goal already asks the user: this one is released
                    // and its call counts as failed.
                    remote.cancel(operationId).subscribe();
                    batch.settle(operation.toolCallId(), failedResult(ONLY_ONE_QUESTION), true);
                }
            }
            case ACCEPTED -> {
                // The result arrives later through deliver.
                return;
            }
            default -> log.warn("Remote outcome not known outcome={} operationId={}", result.outcome(), operationId);
        }
    }

    /**
     * Tells the question of a remote capability to the listener; {@code false} when another one is open.
     *
     * @param goal goal to inspect
     * @param operationId identifier of the remote operation
     * @param question question awaiting an answer
     * @return whether the remote question was accepted
     */
    private boolean ask(GoalRecord goal, String operationId, Object question) {
        String waiting = goal.remoteAwaitingAnswer();
        if (waiting != null && !waiting.equals(operationId)) {
            log.info("Remote capability asked while another one waits goalId={} operationId={}", goal.goalId(),
                    operationId);
            return false;
        }
        goal.setRemoteAwaitingAnswer(operationId);
        listener.onQuestion(goal, operationId, question);
        return true;
    }

    private void finishIfSettled(Batch batch) {
        GoalRecord goal = batch.goal;
        if (!batch.takeReported()) {
            return;
        }
        Results results;
        boolean isFailed;
        synchronized (batch) {
            results = new Results(Map.copyOf(batch.resultsByToolCall), Map.copyOf(batch.metadataByToolCall));
            isFailed = batch.isFailed;
        }
        batch.operationByToolCall.values().forEach(operationById::remove);
        if (!batchByGoal.remove(goal.goalId(), batch)) {
            return;
        }
        // Every call is settled, so no capability of this run waits for an answer any more.
        goal.setRemoteAwaitingAnswer(null);
        listener.onResults(goal, results, isFailed);
    }

    private RemoteResult failed(String operationId, Throwable error) {
        log.warn("Remote call failed operationId={} errorType={}", operationId, error.getClass().getSimpleName(),
                error);
        return new RemoteResult(operationId, RemoteOutcome.FAILED, error.getMessage(), null);
    }

    /**
     * The content of a completed call as text for the agent: text stays as it is, and anything
     * else, such as a map or a list, becomes JSON.
     *
     * @param result value returned by the remote capability
     * @return text for the waiting tool
     */
    static String textOf(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof String text) {
            return text;
        }
        return json(result, String.valueOf(result));
    }

    /**
     * The result of a failed remote call, in the shape the agents read: a business result that
     * says it failed, which is how an agent tells a failed step from one that succeeded.
     *
     * @param reason reason the remote operation failed
     * @return serialized failure for the waiting tool
     */
    static String failedResult(String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("status", "failed");
        body.put("output", reason);
        return json(body, null);
    }

    /**
     * Writes a value as JSON, or returns the fallback when it cannot be written.
     *
     * @param value object to serialize
     * @param fallback text to use if serialization fails
     * @return serialized value or the supplied fallback
     */
    private static String json(Object value, String fallback) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            log.warn("Value could not be written as JSON errorType={}", exception.getClass().getSimpleName());
            return fallback;
        }
    }
}
