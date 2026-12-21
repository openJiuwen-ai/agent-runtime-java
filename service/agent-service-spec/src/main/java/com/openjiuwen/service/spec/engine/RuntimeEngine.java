/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.spec.engine;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Main entry of the runtime.
 *
 * <p>All methods are non-blocking and return Reactor types. HTTP entry points call it directly; a Java host calls it directly, which is the function call of the runtime.
 *
 * <p>The engine owns goals and runs: it records them, routes inputs to them, runs the agent for
 * them and wakes them when what they wait for arrives. It makes no business decision.
 *
 * @since 0.1.6
 */
public interface RuntimeEngine {

    /**
     * Takes an input in and gives it to the goal it belongs to. The goal runs when it is its turn.
     *
     * @param message the input
     * @return acknowledgement of the input
     */
    Mono<Receipt> submit(InboundMessage message);

    /**
     * Returns the output events of a goal, or of a run that has no goal. Retained events are
     * delivered first when the caller asks to resume, then the live events until the goal closes.
     *
     * @param request what to subscribe to
     * @return output events
     */
    Flux<OutputEvent> subscribe(SubscriptionRequest request);

    /**
     * Performs an action on a goal or a run.
     *
     * @param command the command
     * @return acknowledgement of the command
     */
    Mono<Receipt> control(ControlCommand command);

    /**
     * Takes an input in and returns the output events produced while the input is processed. The
     * stream ends when the goal waits for something, closes, or the run ends.
     *
     * @param message the input
     * @return output events of this turn
     */
    Flux<OutputEvent> stream(InboundMessage message);
}
