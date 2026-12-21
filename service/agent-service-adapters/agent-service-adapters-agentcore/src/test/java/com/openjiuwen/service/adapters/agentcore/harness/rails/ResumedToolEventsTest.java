/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.rails;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit tests for the request-owned bridge that carries approval-resume events.
 *
 * <p>The bridge keeps its subscriptions in a static map, so every test uses its own session id.
 */
class ResumedToolEventsTest {

    private static String newSession() {
        return "test-" + UUID.randomUUID();
    }

    @Test
    void publishReachesTheBoundSinkOnly() {
        String session = newSession();
        String other = newSession();
        List<Map<String, Object>> seen = new ArrayList<>();
        ResumedToolEvents.bind(session, new Object(), seen::add);
        ResumedToolEvents.publish(session, "tool_call", Map.of("id", "c1"));
        ResumedToolEvents.publish(other, "tool_call", Map.of("id", "c2"));
        assertEquals(1, seen.size());
        assertEquals("tool_call", seen.get(0).get("type"));
        assertEquals(Map.of("id", "c1"), seen.get(0).get("payload"));
    }

    @Test
    void onlyOneResumeIsActivePerSession() {
        String session = newSession();
        ResumedToolEvents.bind(session, new Object(), payload -> { });
        assertThrows(IllegalStateException.class, () -> ResumedToolEvents.bind(session, new Object(), payload -> { }));
    }

    @Test
    void unbindIgnoresForeignOwners() {
        String session = newSession();
        List<Map<String, Object>> seen = new ArrayList<>();
        Object owner = new Object();
        ResumedToolEvents.bind(session, owner, seen::add);
        ResumedToolEvents.unbind(session, new Object());
        ResumedToolEvents.publish(session, "tool_result", Map.of("ok", true));
        assertEquals(1, seen.size());
        ResumedToolEvents.unbind(session, owner);
        ResumedToolEvents.publish(session, "tool_result", Map.of("ok", false));
        assertEquals(1, seen.size());
    }

    @Test
    void publishWithoutSinkIsANoOp() {
        assertDoesNotThrow(() -> ResumedToolEvents.publish(newSession(), "tool_call", Map.of()));
    }
}
