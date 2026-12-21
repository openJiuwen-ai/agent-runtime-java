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
import java.util.function.BooleanSupplier;

/**
 * One in-memory event window per goal or standalone run. Replay and live registration
 * share a lock. Consumer work (including any transport I/O) runs outside the emit lock.
 */
final class EventLog {
    static final int HISTORY_LIMIT = 512;
    private static final int LIVE_LIMIT = 256;

    private final String goalId;
    private final BooleanSupplier closed;
    private final ArrayDeque<OutputEvent> retained = new ArrayDeque<>();
    private final List<Sinks.Many<OutputEvent>> subscribers = new ArrayList<>();
    private long sequence;
    private long evictedThrough;

    EventLog(String goalId, BooleanSupplier closed) {
        this.goalId = goalId;
        this.closed = closed;
    }

    synchronized OutputEvent emit(String runId, String messageId, EventType type, Object payload) {
        OutputEvent event = new OutputEvent(goalId, runId, messageId, ++sequence, type, payload);
        if (event.isRetained()) {
            if (retained.size() == HISTORY_LIMIT) {
                evictedThrough = retained.removeFirst().sequence();
            }
            retained.addLast(event);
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

    /** Caller subscribes once. A missing cursor starts at the beginning of the available window. */
    synchronized Flux<OutputEvent> stream(Long afterSequence) {
        if (afterSequence != null && (afterSequence < evictedThrough || afterSequence > sequence)) {
            return Flux.error(error(RuntimeErrorCode.EVENT_GAP, "cursor outside retained window"));
        }
        List<OutputEvent> replay = retained.stream()
                .filter(event -> afterSequence == null || event.sequence() > afterSequence).toList();
        if (closed.getAsBoolean()) {
            return Flux.fromIterable(replay);
        }
        Sinks.Many<OutputEvent> target = Sinks.many().unicast().onBackpressureBuffer(
                new ArrayBlockingQueue<>(LIVE_LIMIT));
        subscribers.add(target);
        return Flux.fromIterable(replay).concatWith(target.asFlux().publishOn(Schedulers.parallel(), 16))
                .doFinally(signal -> remove(target));
    }

    /** A single input owns this live feed. The subscription is established before the input can run. */
    synchronized Turn openTurn(String messageId) {
        Sinks.Many<OutputEvent> target = Sinks.many().unicast().onBackpressureBuffer(
                new ArrayBlockingQueue<>(LIVE_LIMIT));
        subscribers.add(target);
        return new Turn(target, messageId);
    }

    final class Turn implements AutoCloseable {
        private final Sinks.Many<OutputEvent> sink;
        private final String messageId;

        private Turn(Sinks.Many<OutputEvent> sink, String messageId) {
            this.sink = sink;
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
        for (Sinks.Many<OutputEvent> target : List.copyOf(subscribers)) {
            target.tryEmitComplete();
        }
        subscribers.clear();
    }

    private static EngineRequestException error(String code, String detail) {
        return new EngineRequestException(RuntimeError.of(code, detail));
    }
}
