/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.service.adapters.agentcore.harness.tools.ManagedCommandRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Verifies the option defaults, validation and immutability of {@link HarnessOptions}.
 */
class HarnessOptionsTest {
    @TempDir
    Path directory;

    @Test
    void defaultsMatchTheProductRuntime() {
        HarnessOptions options = HarnessOptions.defaults();
        assertTrue(options.isTaskLoopEnabled());
        assertEquals(25, options.maxIterations());
        assertEquals(Duration.ofSeconds(600), options.timeout());
        assertTrue(options.additionalRails().isEmpty());
        assertTrue(options.mcps().isEmpty());
        assertTrue(options.skillDirectories().isEmpty());
        // The built-in permission policy asks before a restricted tool runs unless a caller turns it off.
        assertTrue(options.isPermissionPolicyEnabled());
    }

    @Test
    void thePermissionPolicyCanBeTurnedOff() {
        HarnessOptions options = HarnessOptions.builder().permissionPolicy(false).build();
        assertFalse(options.isPermissionPolicyEnabled());
        assertTrue(HarnessOptions.builder().permissionPolicy(true).build().isPermissionPolicyEnabled());
    }

    @Test
    void builderAppliesEverySetting() {
        Object rail = new Object();
        HarnessOptions options = HarnessOptions.builder()
                .addRail(rail)
                .addSkillDirectory("skills")
                .taskLoop(false)
                .maxIterations(3)
                .timeout(Duration.ofSeconds(30))
                .progressiveToolEnabled(true)
                .kvCacheAffinityEnabled(false)
                .build();
        assertEquals(List.of(rail), options.additionalRails());
        assertEquals(List.of("skills"), options.skillDirectories());
        assertFalse(options.isTaskLoopEnabled());
        assertEquals(3, options.maxIterations());
        assertEquals(Duration.ofSeconds(30), options.timeout());
        assertEquals(Boolean.TRUE, options.progressiveToolEnabled());
        assertEquals(Boolean.FALSE, options.kvCacheAffinityEnabled());
    }

    @Test
    void listsAreCopiedSoLaterMutationCannotChangeBuiltOptions() {
        List<Object> rails = new ArrayList<>();
        rails.add(new Object());
        HarnessOptions.Builder builder = HarnessOptions.builder().addRail(rails.get(0));
        HarnessOptions options = builder.build();
        rails.clear();
        assertEquals(1, options.additionalRails().size());
        assertThrows(UnsupportedOperationException.class, () -> options.additionalRails().add(new Object()));
    }

    @Test
    void rejectsNonPositiveIterationLimit() {
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().maxIterations(0));
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().maxIterations(-1));
    }

    @Test
    void rejectsMissingOrNonPositiveTimeout() {
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().timeout(null));
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().timeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder().timeout(Duration.ofSeconds(-5)));
    }

    @Test
    void mcpServersKeepInsertionOrder() {
        McpServerConfig first = McpServerConfig.builder().serverId("first").serverPath("http://localhost/1").build();
        McpServerConfig second = McpServerConfig.builder().serverId("second").serverPath("http://localhost/2")
                .build();
        HarnessOptions options = HarnessOptions.builder().addMcp(first).addMcp(second).build();
        assertEquals(List.of(first, second), options.mcps());
    }

    @Test
    void aFixedRuntimeAndARuntimeFactoryAreExclusive() {
        Function<Path, ManagedCommandRuntime> factory = dir -> null;
        ManagedCommandRuntime runtime = new ManagedCommandRuntime(directory, Map.of());
        try {
            assertThrows(IllegalArgumentException.class, () -> HarnessOptions.builder()
                    .commandRuntime(runtime).commandRuntimeFactory(factory).build());
        } finally {
            runtime.close();
        }
    }

    @Test
    void theRuntimeFactoryReceivesWhateverItIsGiven() {
        Function<Path, ManagedCommandRuntime> factory = dir -> null;
        HarnessOptions options = HarnessOptions.builder().commandRuntimeFactory(factory).build();
        assertSame(factory, options.commandRuntimeFactory());
        assertNull(options.commandRuntime());
        assertThrows(NullPointerException.class, () -> HarnessOptions.builder().commandRuntimeFactory(null));
    }

    @Test
    void anExternalPermissionPolicyIsCopiedAndReplacesTheBuiltInOne() {
        Map<String, Object> body = new java.util.LinkedHashMap<>(
                Map.of("enabled", true, "defaults", Map.of("*", "deny")));
        HarnessOptions options = HarnessOptions.builder().externalPermissionPolicy(body).build();
        body.put("enabled", false);

        // The options own their copy: a caller changing the body afterwards changes nothing.
        assertEquals(Map.of("enabled", true, "defaults", Map.of("*", "deny")), options.permissionPolicyBody());
        assertNull(HarnessOptions.builder().externalPermissionPolicy(null).build().permissionPolicyBody());
    }

    @Test
    void mcpServerEntriesAreBuiltIntoConfigurations() {
        HarnessOptions options = HarnessOptions.builder()
                .addMcpServers("enterprise-bot-1", List.of(Map.of("name", "docs", "transport", "sse",
                        "url", "https://mcp.example.com")))
                .addMcpServers("enterprise-bot-1", List.of(Map.of("name", "broken", "transport", "carrier-pigeon")))
                .build();

        assertEquals(1, options.mcps().size());
        assertEquals("docs", options.mcps().get(0).getServerName());
    }
}
