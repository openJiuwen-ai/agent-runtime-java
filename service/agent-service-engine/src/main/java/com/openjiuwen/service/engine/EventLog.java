/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.EngineRequestException;
import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutputEvent;
import com.openjiuwen.service.spec.engine.RuntimeError;
import com.openjiuwen.service.spec.engine.RuntimeErrorCode;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;

/**
 * One in-memory event window per goal or standalone run. Replay and live registration
 * share a lock. The passive projection runs under that lock in sequence order, so it must
 * not wait for clients. A throwing projection is detached until a later binding installs one.
 */
final class EventLog {
    static final int HISTORY_LIMIT = 512;
    private static final int LIVE_LIMIT = 256;

    private final String goalId;
    private boolean isClosed;
    private final ArrayDeque<OutputEvent> retained = new ArrayDeque<>();
    private final List<Sinks.Many<OutputEvent>> subscribers = new ArrayList<>();
    private Consumer<OutputEvent> projection;
    private long sequence;
    private long evictedThrough;

    EventLog(String goalId) {
        this.goalId = goalId;
    }

    /**
     * One passive projection per bound goal. No worker or subscriber is kept alive between turns.
     *
     * @param receiver consumer of projected output events
     */
    synchronized void project(Consumer<OutputEvent> receiver) {
        if (projection == null && !isClosed) {
            projection = receiver;
        }
    }

    synchronized OutputEvent emit(String runId, String messageId, EventType type, Object payload) {
        OutputEvent event = new OutputEvent(goalId, runId, messageId, ++sequence, type, payload);
        if (event.isRetained()) {
            if (retained.size() == HISTORY_LIMIT) {
                evictedThrough = retained.removeFirst().sequence();
            }
            retained.addLast(event);
        }
        if (projection != null && type != EventType.REMOTE_CALL) {
            try {
                projection.accept(event);
            } catch (RuntimeException failure) {
                projection = null;
            }
        }
        for (Sinks.Many<OutputEvent> target : List.copyOf(subscribers)) {
            Sinks.EmitResult result = target.tryEmitNext(event);
            if (result.isFailure()) {
                subscribers.remove(target);
                // A full unicast buffer can report ZERO_SUBSCRIBER during initial replay.
                if (result == Sinks.EmitResult.FAIL_OVERFLOW || result == Sinks.EmitResult.FAIL_ZERO_SUBSCRIBER) {
                    target.tryEmitError(error(RuntimeErrorCode.OVERLOADED, "observer backlog exceeded"));
                }
            }
        }
        return event;
    }

    /**
     * Caller subscribes once. A missing cursor starts at the beginning of the available window.
     *
     * @param afterSequence last received sequence, or {@code null} for the retained window
     * @return retained events after the cursor followed by live events
     */
    Flux<OutputEvent> stream(Long afterSequence) {
        return Flux.defer(() -> attach(afterSequence));
    }

    private synchronized Flux<OutputEvent> attach(Long afterSequence) {
        if (afterSequence != null && (afterSequence < evictedThrough || afterSequence > sequence)) {
            return Flux.error(error(RuntimeErrorCode.EVENT_GAP, "cursor outside retained window"));
        }
        List<OutputEvent> replay = retained.stream()
                .filter(event -> afterSequence == null || event.sequence() > afterSequence).toList();
        if (isClosed) {
            return Flux.fromIterable(replay);
        }
        var live = listen();
        return Flux.fromIterable(replay).concatWith(live.asFlux().publishOn(Schedulers.parallel(), 16))
                .doFinally(signal -> remove(live));
    }

    private Sinks.Many<OutputEvent> listen() {
        Sinks.Many<OutputEvent> sink = Sinks.many().unicast().onBackpressureBuffer(new ArrayBlockingQueue<>(
                LIVE_LIMIT));
        subscribers.add(sink);
        return sink;
    }

    /**
     * Attach before dispatch so even an immediately completed turn delivers its first event.
     *
     * @param messageId identifier of the input message
     * @return turn collecting output for this message
     */
    synchronized Turn openTurn(String messageId) {
        return new Turn(messageId);
    }

    final class Turn implements AutoCloseable {
        private final Sinks.Many<OutputEvent> sink = listen();
        private final String messageId;

        private Turn(String messageId) {
            this.messageId = messageId;
        }

        Flux<OutputEvent> events() {
            return sink.asFlux().publishOn(Schedulers.parallel(), 16)
                    .filter(event -> messageId.equals(event.messageId()));
        }

        @Override
        public void close() {
            remove(sink);
            sink.tryEmitComplete();
        }
    }

    private synchronized void remove(Sinks.Many<OutputEvent> target) {
        subscribers.remove(target);
    }

    synchronized void completeAll() {
        isClosed = true;
        projection = null;
        for (Sinks.Many<OutputEvent> target : List.copyOf(subscribers)) {
            target.tryEmitComplete();
        }
        subscribers.clear();
    }

    private static EngineRequestException error(String code, String detail) {
        return new EngineRequestException(RuntimeError.of(code, detail));
    }
}
