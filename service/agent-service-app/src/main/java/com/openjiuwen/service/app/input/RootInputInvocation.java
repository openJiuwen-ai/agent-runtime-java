/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.input;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import com.openjiuwen.service.spec.spi.ServeInputBoundaryFactory;
import com.openjiuwen.service.spec.spi.ServeRootState;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Binds a host-owned input boundary after preparation and reports an accepted runtime result.
 *
 * @since 0.1.5
 */
public final class RootInputInvocation {
    private static final Logger log = LoggerFactory.getLogger(RootInputInvocation.class);
    private static final RootInputInvocation NONE = new RootInputInvocation(null);

    private final ServeInputBoundary boundary;
    private final AtomicReference<ServeRootState> outcome = new AtomicReference<>();
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicReference<ServeRootState> signal = new AtomicReference<>();

    private RootInputInvocation(ServeInputBoundary boundary) {
        this.boundary = boundary;
    }

    /**
     * Returns an inactive invocation before the request has been admitted.
     *
     * @return inactive invocation
     */
    public static RootInputInvocation none() {
        return NONE;
    }

    /**
     * Opens the boundary after the handler admits the request.
     * The A2A executor owns final settlement when it supplies a deferred boundary.
     *
     * @param request admitted request
     * @return the direct invocation, or an inactive invocation for A2A
     */
    public static RootInputInvocation begin(ServeRequest request) {
        if (request.getInputTurnContext() instanceof ServeInputBoundaryFactory factory) {
            ServeInputBoundary opened = factory.open(request);
            request.setInputTurnContext(opened);
            if (!(factory instanceof DeferredSettlement) && opened != null) {
                return new RootInputInvocation(opened);
            }
        }
        return NONE;
    }

    /**
     * Arms a server-side factory for a new A2A input.
     *
     * @param request selected user input
     * @param factory host-owned factory
     * @return settlement driven solely by the A2A executor
     */
    public static DeferredSettlement defer(ServeRequest request, ServeInputBoundaryFactory factory) {
        DeferredSettlement settlement = new DeferredSettlement(factory);
        request.setInputTurnContext(factory == null ? null : settlement);
        return settlement;
    }

    /**
     * Records a structured synchronous result.
     *
     * @param response returned response
     * @return the original response
     */
    public QueryResponse returned(QueryResponse response) {
        if (boundary != null) {
            outcome.compareAndSet(null, stateOf(response));
        }
        return response;
    }

    /**
     * Records an execution failure before a successful result was produced.
     */
    public void failed() {
        if (boundary != null) {
            outcome.compareAndSet(null, ServeRootState.FAILED);
        }
    }

    /**
     * Records an execution cancellation before another result is accepted.
     */
    public void cancelled() {
        if (boundary != null) {
            outcome.compareAndSet(null, ServeRootState.CANCELLED);
        }
    }

    /**
     * Releases the handler's task resources and records a cleanup failure.
     *
     * @param handler handler holding the task resources
     * @param taskToken resources acquired for the request
     */
    public void completeTask(AgentHandler handler, Optional<Object> taskToken) {
        boolean isClean = false;
        try {
            handler.completeTask(taskToken);
            isClean = true;
        } finally {
            if (boundary != null && !isClean) {
                outcome.updateAndGet(state -> state == ServeRootState.CANCELLED ? state : ServeRootState.FAILED);
            }
        }
    }

    private static ServeRootState stateOf(QueryResponse response) {
        if (response != null && response.getResult() instanceof Map<?, ?> result) {
            if (result.containsKey("_cancel")) {
                return ServeRootState.CANCELLED;
            }
            if (QueryChunk.TYPE_ERROR.equals(result.get("type")) || "error".equals(result.get("result_type"))) {
                return ServeRootState.FAILED;
            }
            if (result.get("_interrupt") instanceof Map<?, ?> interrupt && !interrupt.isEmpty()) {
                return ServeRootState.WAITING_INPUT;
            }
        }
        return ServeRootState.COMPLETED;
    }

    /**
     * Observes delivered runtime stream signals while preserving downstream callbacks.
     *
     * @param downstream destination for query callbacks
     * @return observer to use for the request
     */
    public QueryStreamObserver observe(QueryStreamObserver downstream) {
        return boundary == null ? downstream : new ObservedStream(this, downstream);
    }

    /**
     * Settles the direct invocation after execution and cleanup.
     *
     * @param isExecutionCancelled whether the runtime cancelled the execution
     */
    public void finish(boolean isExecutionCancelled) {
        if (boundary != null && finished.compareAndSet(false, true)) {
            ServeRootState accepted = outcome.get();
            publish(boundary, accepted == null && isExecutionCancelled ? ServeRootState.CANCELLED : accepted);
        }
    }

    private static void publish(ServeInputBoundary boundary, ServeRootState state) {
        if (boundary == null || state == null) {
            return;
        }
        try {
            boundary.finish(state);
        } catch (RuntimeException | AssertionError failure) {
            log.warn("Input settlement listener failed: {}", failure.getClass().getSimpleName());
        }
    }

    /** Coordinates admission and the authoritative A2A result, in either arrival order. */
    public static final class DeferredSettlement implements ServeInputBoundaryFactory {
        private final ServeInputBoundaryFactory factory;
        private ServeInputBoundary boundary;
        private ServeRootState accepted;

        private DeferredSettlement(ServeInputBoundaryFactory factory) {
            this.factory = factory;
        }

        @Override
        public ServeInputBoundary open(ServeRequest request) {
            ServeInputBoundary opened = factory.open(request);
            ServeRootState result;
            synchronized (this) {
                boundary = opened;
                result = accepted;
            }
            publish(opened, result);
            return opened;
        }

        /**
         * Supplies the first result accepted by the outer executor.
         *
         * @param state accepted result
         */
        public void accept(ServeRootState state) {
            ServeInputBoundary opened;
            synchronized (this) {
                if (accepted != null) {
                    return;
                }
                accepted = state;
                opened = boundary;
            }
            publish(opened, state);
        }
    }

    private record ObservedStream(RootInputInvocation invocation, QueryStreamObserver downstream)
            implements QueryStreamObserver {
        @Override
        public void onNext(QueryChunk chunk) {
            boolean isDeliverable = !downstream.isCancelled();
            downstream.onNext(chunk);
            if (isDeliverable && !downstream.isCancelled() && chunk != null && chunk.getType() != null) {
                invocation.signal.updateAndGet(previous -> switch (chunk.getType()) {
                    case QueryChunk.TYPE_CANCEL -> ServeRootState.CANCELLED;
                    case QueryChunk.TYPE_ERROR -> ServeRootState.FAILED;
                    case QueryChunk.TYPE_INTERRUPT -> previous == null ? ServeRootState.WAITING_INPUT : previous;
                    default -> previous;
                });
            }
        }

        @Override
        public void onError(Throwable error) {
            boolean isDeliverable = !downstream.isCancelled();
            downstream.onError(error);
            if (isDeliverable) {
                invocation.failed();
            }
        }

        @Override
        public void onComplete() {
            complete(downstream::onComplete);
        }

        @Override
        public void onComplete(QueryResponse response) {
            complete(() -> downstream.onComplete(response));
        }

        private void complete(Runnable completion) {
            boolean isDeliverable = !downstream.isCancelled();
            completion.run();
            if (isDeliverable) {
                ServeRootState state = invocation.signal.get();
                invocation.outcome.compareAndSet(null, state == null ? ServeRootState.COMPLETED : state);
            }
        }

        @Override
        public boolean isCancelled() {
            return downstream.isCancelled();
        }
    }
}
