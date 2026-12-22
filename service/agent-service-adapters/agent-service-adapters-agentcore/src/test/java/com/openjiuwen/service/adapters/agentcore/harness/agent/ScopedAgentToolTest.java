/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Verifies that {@link ScopedAgentTool} changes only the Core resource id of the wrapped tool.
 */
class ScopedAgentToolTest {

    @Test
    void prefixesTheResourceIdAndKeepsTheModelVisibleName() {
        ScopedAgentTool scoped = new ScopedAgentTool("harness.instance.a", new EchoTool());
        assertEquals("harness.instance.a.echo", scoped.getCard().getId());
        assertEquals("echo", scoped.getCard().getName());
    }

    @Test
    void copiesTheCardFlagsOfTheDelegate() {
        ToolCard card = new ToolCard("echo", "echo", "d");
        card.setParallelSafe(false);
        card.setStateless(true);
        card.setIdempotent(true);
        ScopedAgentTool scoped = new ScopedAgentTool("s", new Tool(card) {
            @Override
            public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
                return null;
            }
        });
        assertEquals(false, scoped.getCard().isParallelSafe());
        assertEquals(true, scoped.getCard().isStateless());
        assertEquals(true, scoped.getCard().isIdempotent());
    }

    @Test
    void delegatesInvocationAndStreaming() throws Exception {
        ScopedAgentTool scoped = new ScopedAgentTool("s", new EchoTool());
        assertEquals("probe", scoped.invoke(Map.of(), Map.of()));
        Iterator<Object> streamed = scoped.stream(Map.of(), Map.of());
        assertTrue(streamed.hasNext());
        assertEquals("probe", streamed.next());
    }

    /** A tool that returns its input keyword argument. */
    private static final class EchoTool extends Tool {
        EchoTool() {
            super(new ToolCard("echo", "echo", "returns the probe value"));
        }

        @Override
        public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return "probe";
        }

        @Override
        public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
            return List.<Object>of("probe").iterator();
        }
    }
}
