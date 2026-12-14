/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.engine;

import com.openjiuwen.service.spec.engine.EventType;
import com.openjiuwen.service.spec.engine.OutputEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * The output events of one goal, or of one run that has no goal.
 *
 * <p>Every event gets a sequence number in the order it is emitted. Key events are retained so
 * that a subscriber can catch up after a disconnect; transient events are only delivered live.
 *
 * <p>Events are handed out under a lock so that a subscriber that joins while events are being
 * emitted sees each event exactly once: first the retained events it missed, then the live ones.
 *
 * @since 0.1.6
 */
final class EventLog {

    private static final Logger log = LoggerFactory.getLogger(EventLog.class);

    private final String goalId;
    private final BooleanSupplier closed;

    private final List<OutputEvent> retained = new ArrayList<>();
    private final List<Sinks.Many<OutputEvent>> subscribers = new CopyOnWriteArrayList<>();
    private long sequence;

    EventLog(String goalId, BooleanSupplier closed) {
        this.goalId = goalId;
        this.closed = closed;
    }

    /**
     * Emits an event.
     *
     * @param runId run that produced the event
     * @param messageId message the event belongs to; may be {@code null}
     * @param type event type
     * @param payload event content
     * @return the emitted event
     */
    OutputEvent emit(String runId, String messageId, EventType type, Object payload) {
        OutputEvent event;
        synchronized (this) {
            event = new OutputEvent(goalId, runId, messageId, ++sequence, type, payload);
            if (event.isRetained()) {
                retained.add(event);
            }
            // The subscribers are fed under the same lock: a sink takes one event at a time, and
            // an event handed over by two threads at once would be lost.
            for (Sinks.Many<OutputEvent> target : subscribers) {
                if (target.tryEmitNext(event).isFailure()) {
                    log.warn("Event was not delivered goalId={} runId={} sequence={} type={}", goalId, runId,
                            event.sequence(), type);
                }
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("Event emitted goalId={} runId={} sequence={} type={}", goalId, runId, event.sequence(), type);
        }
        return event;
    }

    /**
     * Returns a stream of the events.
     *
     * @param afterSequence position to resume after; {@code null} starts from the beginning
     * @return the retained events after the position, then the live events; completes when the
     *     owner is closed and everything was delivered
     */
    Flux<OutputEvent> stream(Long afterSequence) {
        Sinks.Many<OutputEvent> target = Sinks.many().unicast().onBackpressureBuffer();
        boolean complete;
        synchronized (this) {
            for (OutputEvent event : retained) {
                if (afterSequence == null || event.sequence() > afterSequence) {
                    target.tryEmitNext(event);
                }
            }
            complete = closed.getAsBoolean();
            if (!complete) {
                subscribers.add(target);
            }
        }
        if (complete) {
            target.tryEmitComplete();
        }
        return target.asFlux().doOnCancel(() -> subscribers.remove(target));
    }

    /**
     * Returns a stream of the events that are emitted from now on.
     *
     * @return the live events; completes when the owner is closed
     */
    Flux<OutputEvent> streamLive() {
        return stream(sequence);
    }

    /** Completes every subscriber. Called when the owner is closed. */
    void completeAll() {
        for (Sinks.Many<OutputEvent> target : subscribers) {
            subscribers.remove(target);
            target.tryEmitComplete();
        }
    }
}
