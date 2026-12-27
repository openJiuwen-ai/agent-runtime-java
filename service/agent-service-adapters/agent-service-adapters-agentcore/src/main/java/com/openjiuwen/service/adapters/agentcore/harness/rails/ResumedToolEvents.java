/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Request-owned result bridge for Core's synchronous InteractiveInput resume path.
 *
 * @since 2026-12-21
 */
public final class ResumedToolEvents {
    private static final ConcurrentHashMap<String, Subscription> SINKS = new ConcurrentHashMap<>();

    private ResumedToolEvents() { }

    private record Subscription(Object owner, Consumer<Map<String, Object>> sink) { }

    /**
     * Registers the sink that receives the events of one session while a tool call waits for its result.
     *
     * @param sessionId the session the sink belongs to
     * @param owner the request that owns the sink; only it may unbind the sink
     * @param sink the consumer that receives every event of the session
     * @throws IllegalStateException when the session already has a sink
     */
    public static void bind(String sessionId, Object owner, Consumer<Map<String, Object>> sink) {
        if (SINKS.putIfAbsent(sessionId, new Subscription(owner, sink)) != null) {
            throw new IllegalStateException("An approval resume is already active for this session");
        }
    }

    /**
     * Removes the sink of the session, but only when the request asking for it is the one that bound it.
     *
     * @param sessionId the session whose sink is removed
     * @param owner the request that bound the sink
     */
    public static void unbind(String sessionId, Object owner) {
        SINKS.computeIfPresent(sessionId, (id, subscription) -> subscription.owner() == owner ? null : subscription);
    }

    /**
     * Hands one event to the sink of the session. A session without a sink drops the event.
     *
     * @param sessionId the session the event belongs to
     * @param type the type of the event
     * @param payload the content of the event
     */
    public static void publish(String sessionId, String type, Map<String, Object> payload) {
        Subscription subscription = SINKS.get(sessionId);
        if (subscription != null) {
            subscription.sink().accept(Map.of("type", type, "payload", payload));
        }
    }
}
