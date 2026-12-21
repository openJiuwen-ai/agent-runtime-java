/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.protocol.a2a.sdk;

import com.openjiuwen.service.protocol.a2a.storage.GuardedTaskStore;
import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.InboundMessage;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RuntimeEngine;
import com.openjiuwen.service.spec.engine.TrustedSubject;
import com.openjiuwen.service.spec.security.EntryAccess;

import org.a2aproject.sdk.server.agentexecution.AgentExecutor;
import org.a2aproject.sdk.server.agentexecution.RequestContext;
import org.a2aproject.sdk.server.events.QueueManager;
import org.a2aproject.sdk.server.tasks.AgentEmitter;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskNotCancelableError;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Common execution path for SendMessage and SendStreamingMessage. */
public final class EngineAgentExecutor implements AgentExecutor, AutoCloseable {
    public static final String PREVIOUS = EngineAgentExecutor.class.getName() + ".previous";
    private static final Logger log = LoggerFactory.getLogger(EngineAgentExecutor.class);
    private final String agent;
    private final RuntimeEngine engine;
    private final GuardedTaskStore store;
    private final A2aTaskUpdates updates;

    public EngineAgentExecutor(String agent, RuntimeEngine engine, GuardedTaskStore store, QueueManager queues) {
        this.agent = agent;
        this.engine = engine;
        this.store = store;
        this.updates = new A2aTaskUpdates(engine, store, queues);
    }

    @Override
    public void execute(RequestContext context, AgentEmitter emitter) {
        String id = context.getTaskId();
        Map<String, Object> state = context.getCallContext().getState();
        TrustedSubject subject = (TrustedSubject) state.get(EntryAccess.SUBJECT);
        Task previous = (Task) state.get(PREVIOUS);
        if (previous == null) {
            store.claim(id, subject);
        }
        try {
            Task appended = context.getTask();
            if (previous != null && appended == null) {
                appended = store.owned(id, subject);
            }
            if (previous == null) {
                Task submitted = Task.builder().id(id).contextId(context.getContextId())
                        .status(new TaskStatus(TaskState.TASK_STATE_SUBMITTED))
                        .history(List.of(context.getMessage())).build();
                store.deliver(id, submitted, current -> current == null, emitter::emitEvent);
            } else if (!appended.equals(store.owned(id, subject))) {
                throw new IllegalStateException("Reply initialization is no longer current");
            }
            InboundMessage input = A2aTaskMapper.inbound(agent, context.getContextId(), subject,
                    context.getMessage(), appended);
            A2aTaskUpdates.Delivery delivery = updates.new Delivery(id, input);
            // The SDK worker is bounded. Pull a single event at a time and confirm its save before the next.
            try (Stream<OutputEvent> events = engine.stream(input).timeout(Duration.ofMinutes(5)).toStream(1)) {
                var iterator = events.iterator();
                while (iterator.hasNext()) {
                    if (delivery.accept(iterator.next(), emitter::emitEvent)) {
                        return;
                    }
                }
                updates.observe(delivery);
            } catch (EngineRequestException refused) {
                // Letting this escape causes the SDK to turn a request error into a FAILED task.
                delivery.rejected(previous, appended, emitter::emitEvent);
            }
        } catch (RuntimeException unknown) {
            // No proof of business failure. Preserve the last committed snapshot and never replay the input.
            log.warn("A2A delivery unconfirmed, check GetTask ({})", unknown.getClass().getSimpleName());
        } finally {
            store.finishSend(id);
        }
    }

    @Override
    public void cancel(RequestContext context, AgentEmitter emitter) {
        // CancelTask is checked and refused before DefaultRequestHandler can invoke this method.
        throw new TaskNotCancelableError();
    }

    @Override
    public void close() {
        updates.close();
    }
}
