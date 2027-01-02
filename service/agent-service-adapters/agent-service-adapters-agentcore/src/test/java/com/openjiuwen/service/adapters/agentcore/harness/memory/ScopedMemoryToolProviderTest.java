/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.memory;

import com.openjiuwen.core.foundation.tool.Tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ScopedMemoryToolProviderTest {

    @Test
    void bindsSchemasToThePortWithoutAcceptingAScopeFromModelArguments() {
        MemoryLifecyclePort port = new MemoryLifecyclePort() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String prefetch(String query, Map<String, Object> scope) {
                return "";
            }

            @Override
            public void syncTurn(String user, String assistant, Map<String, Object> scope) {
            }

            @Override
            public List<Map<String, Object>> toolSchemas() {
                return List.of(
                        Map.of(
                                "name", "memory_search",
                                "description", "search",
                                "parameters", Map.of("type", "object")),
                        Map.of(
                                "name", "memory_add",
                                "description", "store",
                                "parameters", Map.of("type", "object")));
            }

            @Override
            public Map<String, Object> executeTool(String toolName, Map<String, Object> args,
                    Map<String, Object> scope) {
                return Map.of("success", true, "tool", toolName, "scope", scope);
            }
        };

        List<Tool> tools = ScopedMemoryToolProvider.create(port, "request-1");

        assertThat(tools).hasSize(2);
        assertThat(tools).anySatisfy(tool -> {
            assertThat(tool.getCard().getName()).isEqualTo("memory_add");
            assertThat(tool.getCard().getId()).contains("memory_add").contains("request-1");
            assertThat(tool.invoke(Map.of("content", "likes tea", "org", "attacker"), Map.of()))
                    .asString().contains("memory_add").doesNotContain("attacker");
        });
        assertThat(tools).anySatisfy(tool -> {
            assertThat(tool.getCard().getName()).isEqualTo("memory_search");
            assertThat(tool.getCard().getId()).contains("memory_search").contains("request-1");
        });
    }
}
