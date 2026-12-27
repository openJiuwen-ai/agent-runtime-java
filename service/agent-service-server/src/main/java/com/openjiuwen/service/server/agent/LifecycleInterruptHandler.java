/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.server.agent;

import com.openjiuwen.service.spec.lifecycle.AgentInterruptHandler;
import com.openjiuwen.service.spec.lifecycle.InterruptReason;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Carries the SDK's lifecycle interrupts to the agent that is running the conversation.
 *
 * <p>The SDK cancels an in-flight stream in two situations the E2A protocol cannot see: when the service shuts
 * down and drains its active streams, and when the A2A pause or terminate operation stops a conversation. In
 * both cases the orchestrator only stops the frames from reaching the client; the model loop would keep
 * running and spending tokens until it ends on its own. The orchestrator then notifies every
 * {@link AgentInterruptHandler}; this implementation is the one that makes the loop stop, by interrupting the
 * thread that runs it through {@link RoutingAgentHandler#interrupt(String)}.
 *
 * <p>Interrupts that arrive over the E2A protocol ({@code chat.interrupt}) do not pass through here. The E2A
 * handler calls the routing handler directly, so the two paths share the mechanism but not the entry.
 *
 * @since 2026-12-19
 */
public final class LifecycleInterruptHandler implements AgentInterruptHandler {

    private static final Logger log = LoggerFactory.getLogger(LifecycleInterruptHandler.class);

    private final RoutingAgentHandler routing;

    /**
     * Creates the handler.
     *
     * @param routing the process-wide handler whose conversations are interrupted
     */
    public LifecycleInterruptHandler(RoutingAgentHandler routing) {
        this.routing = routing;
    }

    @Override
    public void interrupt(String conversationId, InterruptReason reason) {
        boolean isRunning = routing.interrupt(conversationId);
        if (isRunning) {
            log.info("Lifecycle interrupt reached the agent of conversation {}, reason={}", conversationId, reason);
        }
    }
}
