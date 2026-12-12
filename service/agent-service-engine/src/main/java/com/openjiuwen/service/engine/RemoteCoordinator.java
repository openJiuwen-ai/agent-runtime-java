/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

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
 * Calls remote capabilities for tasks and routes the results back.
 *
 * <p>The engine never waits for a remote capability on a thread. It starts the calls and returns;
 * each result arrives later on another thread and wakes the goal when it is its turn.
 *
 * @since 0.1.6
 */
final class RemoteCoordinator {

    /** Receives what the coordinator cannot handle by itself. */
    interface Listener {

        /**
         * Called when every remote call of a goal is settled.
         *
         * @param goal the goal
         * @param results results keyed by tool call identifier
         * @param failed whether at least one call failed
         */
        void onResults(GoalRecord goal, Map<String, String> results, boolean failed);

        /**
         * Called when a remote capability asks the user to answer.
         *
         * @param goal the goal
         * @param operationId identifier of the operation that asked
         * @param question the question
         */
        void onQuestion(GoalRecord goal, String operationId, Object question);
    }

    private static final Logger log = LoggerFactory.getLogger(RemoteCoordinator.class);

    /** The remote calls of one interrupt, settled together. */
    private static final class Batch {
        private final GoalRecord goal;
        private final Map<String, String> operationByToolCall = new LinkedHashMap<>();
        private final Map<String, String> results = new LinkedHashMap<>();
        private boolean failed;
        private boolean reported;

        private Batch(GoalRecord goal) {
            this.goal = goal;
        }

        private synchronized boolean isSettled() {
            return results.size() == operationByToolCall.size();
        }

        private synchronized void settle(String toolCallId, String result, boolean callFailed) {
            results.put(toolCallId, result);
            failed |= callFailed;
        }
    }

    private final RemoteInvoker remote;
    private final Listener listener;
    private final ConcurrentMap<String, String> toolCallByOperation = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Batch> batchByOperation = new ConcurrentHashMap<>();

    RemoteCoordinator(RemoteInvoker remote, Listener listener) {
        this.remote = remote;
        this.listener = listener;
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
            toolCallByOperation.put(operationId, request.toolCallId());
            batchByOperation.put(operationId, batch);
            calls.put(operationId, new RemoteCall(goal.goalId(), goal.currentRunId(), operationId,
                    request.capability(), request.request(), subject));
        }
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
        Batch batch = batchByOperation.get(result.operationId());
        if (batch == null) {
            log.warn("Remote result without a waiting goal operationId={}", result.operationId());
            return false;
        }
        settle(result.operationId(), result);
        return true;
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

    /**
     * Drops an operation whose result nobody waits for any more.
     *
     * @param operationId identifier of the operation
     */
    void cancel(String operationId) {
        Batch batch = batchByOperation.remove(operationId);
        toolCallByOperation.remove(operationId);
        if (batch == null) {
            return;
        }
        batch.operationByToolCall.values().forEach(id -> {
            batchByOperation.remove(id);
            toolCallByOperation.remove(id);
        });
        remote.cancel(operationId).subscribe();
    }

    private void settle(String operationId, RemoteResult result) {
        Batch batch = batchByOperation.get(operationId);
        String toolCallId = toolCallByOperation.get(operationId);
        if (batch == null || toolCallId == null) {
            log.warn("Remote result arrived twice or late operationId={}", operationId);
            return;
        }
        switch (result.outcome()) {
            case COMPLETED:
                batch.settle(toolCallId, String.valueOf(result.result()), false);
                break;
            case FAILED:
                batch.settle(toolCallId, String.valueOf(result.result()), true);
                break;
            case INPUT_REQUIRED:
                batch.goal.setRemoteAwaitingAnswer(operationId);
                listener.onQuestion(batch.goal, operationId, result.question());
                break;
            case ACCEPTED:
            default:
                // The result arrives later through deliver.
                break;
        }
        finishIfSettled(batch);
    }

    private void finishIfSettled(Batch batch) {
        Map<String, String> results;
        boolean failed;
        synchronized (batch) {
            if (!batch.isSettled() || batch.reported) {
                return;
            }
            batch.reported = true;
            results = Map.copyOf(batch.results);
            failed = batch.failed;
        }
        batch.operationByToolCall.values().forEach(operationId -> {
            batchByOperation.remove(operationId);
            toolCallByOperation.remove(operationId);
        });
        batch.goal.setRemoteAwaitingAnswer(null);
        listener.onResults(batch.goal, results, failed);
    }

    private RemoteResult failed(String operationId, Throwable error) {
        log.warn("Remote call failed operationId={} errorType={}", operationId, error.getClass().getSimpleName(),
                error);
        return new RemoteResult(operationId, RemoteOutcome.FAILED, error.getMessage(), null);
    }
}
