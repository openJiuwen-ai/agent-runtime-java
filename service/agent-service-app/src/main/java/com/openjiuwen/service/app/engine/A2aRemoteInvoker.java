/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.engine;

import com.openjiuwen.service.app.controller.a2a.A2aPartContent;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.spec.engine.RemoteInvoker;
import com.openjiuwen.service.spec.engine.RemoteOutcome;
import com.openjiuwen.service.spec.engine.RemoteResult;
import com.openjiuwen.service.spec.engine.RemoteResultSink;

import reactor.core.publisher.Mono;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Calls remote capabilities that are A2A agents.
 *
 * <p>It is the implementation of {@link RemoteInvoker} for A2A: the runtime engine calls remote
 * capabilities through the interface, and this class binds it to the existing A2A client. The
 * capability of a call names a remote agent of the runtime's configuration.
 *
 * <p>Four outcomes are told apart: a final result, a failure, a question for the user, and an
 * acceptance whose result arrives later. An acceptance exists only when the application configures
 * a callback address: the remote agent then delivers the result by calling the runtime back, and
 * the result reaches the engine through {@link RemoteResultSink}.
 *
 * @since 0.1.6
 */
public final class A2aRemoteInvoker implements RemoteInvoker, RemoteResultCallbackReceiver {
    /** Metadata key through which the A2A client is told where to send the callback. */
    private static final String CALLBACK_URL = "runtime.a2a.callbackUrl";

    /** Metadata key through which the A2A client is told the identifier of the callback. */
    private static final String CALLBACK_ID = "runtime.a2a.callbackId";

    private final RemoteAgentCaller caller;

    private final String callbackUrl;

    private final com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry catalog;

    private final Map<String, Operation> operations = new ConcurrentHashMap<>();

    private volatile RemoteResultSink sink;

    /**
     * Creates the invoker.
     *
     * @param remoteCaller the A2A client of the runtime
     * @param remoteCallbackUrl where remote agents deliver results that arrive later; {@code null}
     *     disables it, and every call then waits for its final outcome
     */
    public A2aRemoteInvoker(RemoteAgentCaller remoteCaller, String remoteCallbackUrl) {
        this(remoteCaller, remoteCallbackUrl, null);
    }

    /**
     * Creates the invoker with the directory of remote agents.
     *
     * <p>Only a remote agent whose card says that it sends push notifications is called with the
     * callback address. Other remote agents are waited for, whatever the address says.
     *
     * @param remoteCaller the A2A client of the runtime
     * @param remoteCallbackUrl where remote agents deliver results that arrive later; {@code null}
     *     disables it
     * @param remoteAgents the remote agents the runtime knows; {@code null} when every remote agent
     *     is treated as not sending notifications
     */
    public A2aRemoteInvoker(RemoteAgentCaller remoteCaller, String remoteCallbackUrl,
            com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry remoteAgents) {
        if (remoteCaller == null) {
            throw new IllegalArgumentException("remoteCaller is required");
        }
        caller = remoteCaller;
        callbackUrl = remoteCallbackUrl == null || remoteCallbackUrl.isBlank() ? null : remoteCallbackUrl;
        catalog = remoteAgents;
    }

    /**
     * Whether results of the remote agent can arrive through the callback.
     *
     * @param agentName name used to look up the remote agent
     * @return whether the provider can deliver results by callback
     */
    private boolean callbackPossible(String agentName) {
        if (callbackUrl == null || catalog == null) {
            return false;
        }
        return catalog.get(agentName).map(entry -> entry.card() != null && entry.card().capabilities() != null
                && Boolean.TRUE.equals(entry.card().capabilities().pushNotifications())).orElse(false);
    }

    @Override
    public void bind(RemoteResultSink resultSink) {
        sink = resultSink;
    }

    @Override
    public Mono<RemoteResult> invoke(com.openjiuwen.service.spec.engine.RemoteCall call) {
        return Mono.create(emitter -> {
            Operation operation = new Operation(call.capability(), contextIdOf(call));
            operation.metadata.put("userId", call.subject().userId());
            operation.metadata.putAll(contextOf(call));
            operations.put(call.operationId(), operation);
            emitter.onCancel(() -> forget(call.operationId()));
            Artifacts artifacts = new Artifacts();
            call(operation, messageOf(call), false, artifacts).whenComplete((outcome, failure) -> {
                if (failure != null) {
                    emitter.success(failed(call.operationId(), failure));
                    return;
                }
                if (callbackPossible(call.capability()) && isPending(outcome)) {
                    // With a callback address the client returns as soon as the remote agent took
                    // the work; the result arrives through the callback. An outcome that is final,
                    // or a real question, is used as it is even with a callback address.
                    rememberTask(operation, outcome);
                    emitter.success(new RemoteResult(call.operationId(), RemoteOutcome.ACCEPTED, outcome.result(),
                            null));
                    return;
                }
                emitter.success(outcomeOf(call.operationId(), outcome, artifacts));
            });
        });
    }

    @Override
    public Mono<RemoteResult> reply(String operationId, Object answer) {
        return Mono.create(emitter -> {
            Operation operation = operations.get(operationId);
            if (operation == null || operation.remoteTaskId == null) {
                emitter.success(new RemoteResult(operationId, RemoteOutcome.FAILED,
                        "the remote operation is not waiting for an answer", null));
                return;
            }
            emitter.onCancel(() -> forget(operationId));
            Artifacts artifacts = new Artifacts();
            call(operation, answer == null ? "" : String.valueOf(answer), true, artifacts)
                    .whenComplete((outcome, failure) -> {
                if (failure != null) {
                    emitter.success(failed(operationId, failure));
                    return;
                }
                emitter.success(outcomeOf(operationId, outcome, artifacts));
            });
        });
    }

    /**
     * {@inheritDoc}
     *
     * <p>The A2A client of this runtime has no call that asks a remote agent to stop a task. The
     * operation is dropped here, and a result that arrives later is not handed to a goal any more.
     * What the remote agent already did is not undone.
     */
    @Override
    public Mono<Void> cancel(String operationId) {
        forget(operationId);
        return Mono.empty();
    }

    /**
     * Hands in a task that a remote agent delivered by calling the runtime back.
     *
     * @param task the task of the remote agent
     * @return {@code true} when the task belongs to an operation that was accepted earlier
     */
    @Override
    public boolean accept(Task task) {
        if (task == null || task.id() == null) {
            return false;
        }
        RemoteResultSink target = sink;
        for (Map.Entry<String, Operation> entry : operations.entrySet()) {
            Operation operation = entry.getValue();
            // The task is matched by its identifier, or by the context of the call when the
            // remote agent reports the outcome before it said which task it opened.
            boolean isKnown = task.id().equals(operation.remoteTaskId)
                    || operation.remoteTaskId == null && task.contextId() != null
                            && task.contextId().equals(operation.contextId);
            if (isKnown) {
                // The task is handled only when the engine took it; otherwise the caller is told
                // so, for example when the goal closed before the result arrived.
                return target != null && target.accept(outcomeOf(entry.getKey(), outcomeOf(task), new Artifacts()));
            }
        }
        return false;
    }

    private CompletableFuture<RemoteCallOutcome> call(Operation operation, String message, boolean isReply,
            Artifacts artifacts) {
        Map<String, Object> metadata = new LinkedHashMap<>(operation.metadata);
        if (!isReply && callbackPossible(operation.agentName)) {
            metadata.put(CALLBACK_URL, callbackUrl);
            metadata.put(CALLBACK_ID, "push-" + operation.contextId);
        }
        com.openjiuwen.service.app.controller.a2a.client.RemoteCall call =
                new com.openjiuwen.service.app.controller.a2a.client.RemoteCall(operation.agentName, message,
                operation.contextId,
                isReply ? operation.remoteTaskId : null, metadata, Map.of(), true);
        try {
            return caller.callOutcome(call, artifacts);
        } catch (RuntimeException failure) {
            CompletableFuture<RemoteCallOutcome> failed = new CompletableFuture<>();
            failed.completeExceptionally(failure);
            return failed;
        }
    }

    /**
     * Turns the outcome of the A2A client into the outcome of the runtime engine.
     *
     * @param operationId identifier of the operation
     * @param outcome outcome of the A2A client
     * @return the outcome for the runtime engine
     */

    /**
     * Whether an outcome only says that the remote agent took the work and will call back. The
     * client reports this case as a question with a fixed prompt.
     *
     * @param outcome response from the remote client
     * @return whether the client expects a later callback
     */
    private static boolean isPending(RemoteCallOutcome outcome) {
        TaskState state = outcome.remoteState();
        return (state == null || !state.isFinal()) && outcome.result() == null
                && A2ARemoteAgentClient.CALLBACK_PENDING_PROMPT.equals(outcome.inputPrompt());
    }

    private RemoteResult outcomeOf(String operationId, RemoteCallOutcome response, Artifacts artifacts) {
        RemoteCallOutcome outcome = response;
        // A remote agent may state the outcome of an existing task without repeating what the
        // task produced; what it produced during the call is then the result.
        if (outcome.remoteState() == TaskState.TASK_STATE_COMPLETED && (outcome.result() == null
                || outcome.result().isBlank()) && !artifacts.text().isBlank()) {
            outcome = new RemoteCallOutcome(outcome.remoteTaskId(), outcome.remoteState(), outcome.resultCategory(),
                    artifacts.text(), outcome.inputPrompt(), outcome.remoteFailure(), outcome.responseMetadata());
        }
        rememberTask(operationId, outcome);
        TaskState state = outcome.remoteState() == null ? TaskState.TASK_STATE_FAILED : outcome.remoteState();
        if (state == TaskState.TASK_STATE_COMPLETED) {
            forget(operationId);
            return new RemoteResult(operationId, RemoteOutcome.COMPLETED, outcome.result(), null,
                    outcome.responseMetadata());
        }
        if (state.isInterrupted()) {
            return new RemoteResult(operationId, RemoteOutcome.INPUT_REQUIRED, null,
                    outcome.inputPrompt() == null || outcome.inputPrompt().isBlank() ? "需要您的确认"
                            : outcome.inputPrompt());
        }
        forget(operationId);
        String reason = outcome.result() == null || outcome.result().isBlank() ? state.name() : outcome.result();
        return new RemoteResult(operationId, RemoteOutcome.FAILED, reason, null);
    }

    /**
     * Reads a task that a remote agent delivered from its outcome.
     *
     * @param task task returned by the remote agent
     * @return outcome derived from the terminal or waiting task state
     */
    private static RemoteCallOutcome outcomeOf(Task task) {
        TaskState state = task.status() == null || task.status().state() == null ? TaskState.TASK_STATE_FAILED
                : task.status().state();
        if (state.isInterrupted() && task.status().message() != null) {
            StringBuilder prompt = new StringBuilder();
            for (var part : task.status().message().parts()) {
                if (part instanceof org.a2aproject.sdk.spec.TextPart text) {
                    prompt.append(text.text());
                }
            }
            return new RemoteCallOutcome(task.id(), state, null, null, prompt.toString(), null);
        }
        return new RemoteCallOutcome(task.id(), state, null, A2aPartContent.extractTaskResult(task), null, null,
                A2aPartContent.extractTaskResponseMetadata(task));
    }

    private void rememberTask(String operationId, RemoteCallOutcome outcome) {
        Operation operation = operations.get(operationId);
        if (operation != null) {
            rememberTask(operation, outcome);
        }
    }

    private static void rememberTask(Operation operation, RemoteCallOutcome outcome) {
        if (outcome != null && outcome.remoteTaskId() != null && !outcome.remoteTaskId().isBlank()) {
            operation.remoteTaskId = outcome.remoteTaskId();
        }
    }

    private RemoteResult failed(String operationId, Throwable failure) {
        forget(operationId);
        return new RemoteResult(operationId, RemoteOutcome.FAILED, failure.getMessage() == null
                ? failure.getClass().getSimpleName() : failure.getMessage(), null);
    }

    private void forget(String operationId) {
        operations.remove(operationId);
    }

    /**
     * What the remote agent produced during one call. The status events are not needed; the
     * artifacts are kept because the outcome does not always carry them.
     */
    private static final class Artifacts implements RemoteAgentCaller.EventObserver {
        private final StringBuilder text = new StringBuilder();

        @Override
        public void onStatus(org.a2aproject.sdk.spec.TaskStatusUpdateEvent event) {
        }

        @Override
        public void onArtifact(org.a2aproject.sdk.spec.TaskArtifactUpdateEvent event) {
            String part = A2aPartContent.extract(event.artifact().parts());
            if (part != null) {
                text.append(part);
            }
        }

        /**
         * What was produced, as text; empty when the remote agent produced nothing.
         *
         * @return accumulated artifact text, possibly empty
         */
        String text() {
            return text.toString();
        }
    }

    /** One operation: which remote agent was called, under which context, and the task it opened. */
    private static final class Operation {
        private final String agentName;
        private final String contextId;
        private final Map<String, Object> metadata = new LinkedHashMap<>();
        private volatile String remoteTaskId;

        private Operation(String name, String context) {
            agentName = name;
            contextId = context;
        }
    }

    /**
     * The text to send: the message of the request, or the request itself.
     *
     * @param call outbound remote operation
     * @return text of the outbound request
     */
    private static String messageOf(com.openjiuwen.service.spec.engine.RemoteCall call) {
        Object request = call.payload();
        if (call.payload() instanceof Map<?, ?> map && map.get("message") != null) {
            return String.valueOf(map.get("message"));
        }
        return String.valueOf(request);
    }

    /**
     * The context of the request, sent as metadata of the A2A message.
     *
     * @param call outbound remote operation
     * @return metadata to include with the remote message
     */
    private static Map<String, Object> contextOf(com.openjiuwen.service.spec.engine.RemoteCall call) {
        if (call.payload() instanceof Map<?, ?> map && map.get("context") instanceof Map<?, ?> context) {
            Map<String, Object> metadata = new LinkedHashMap<>();
            context.forEach((key, value) -> metadata.put(String.valueOf(key), value));
            return metadata;
        }
        return Map.of();
    }

    /**
     * The A2A context of an operation: one per goal, so that a remote agent sees one conversation.
     *
     * @param call outbound remote operation
     * @return conversation identifier for the remote operation
     */
    private static String contextIdOf(com.openjiuwen.service.spec.engine.RemoteCall call) {
        return call.goalId() == null || call.goalId().isBlank() ? call.operationId() : call.goalId() + '_'
                + call.operationId();
    }
}
