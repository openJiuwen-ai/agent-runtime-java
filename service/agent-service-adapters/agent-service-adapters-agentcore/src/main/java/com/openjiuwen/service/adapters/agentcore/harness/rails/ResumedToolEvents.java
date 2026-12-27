/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Request-owned result bridge for Core's synchronous InteractiveInput resume path. */
public final class ResumedToolEvents {
    private static final ConcurrentHashMap<String, Subscription> SINKS = new ConcurrentHashMap<>();

    private ResumedToolEvents() { }

    private record Subscription(Object owner, Consumer<Map<String, Object>> sink) { }

    public static void bind(String sessionId, Object owner, Consumer<Map<String, Object>> sink) {
        if (SINKS.putIfAbsent(sessionId, new Subscription(owner, sink)) != null) {
            throw new IllegalStateException("An approval resume is already active for this session");
        }
    }

    public static void unbind(String sessionId, Object owner) {
        SINKS.computeIfPresent(sessionId, (id, subscription) -> subscription.owner() == owner ? null : subscription);
    }

    public static void publish(String sessionId, String type, Map<String, Object> payload) {
        Subscription subscription = SINKS.get(sessionId);
        if (subscription != null) {
            subscription.sink().accept(Map.of("type", type, "payload", payload));
        }
    }
}
