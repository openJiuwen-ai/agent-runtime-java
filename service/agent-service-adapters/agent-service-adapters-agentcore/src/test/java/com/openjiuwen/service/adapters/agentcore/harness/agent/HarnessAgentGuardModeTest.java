/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.harness.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.harness.rails.security.AgentGuardConfig;
import com.openjiuwen.harness.rails.security.DefenseMode;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for the mapping between the three run modes and the rail's configuration.
 *
 * <p>The rail decides a defense's mode from two switches that do not line up with the three modes, so the
 * mapping is verified through the rail's own {@link AgentGuardConfig}, not by looking at the tree.
 */
class HarnessAgentGuardModeTest {
    /** The five defense ids of the rail; its constants are package private in agent-core. */
    private static final List<String> DEFENSES = List.of("prompt_injection_direct", "script_provenance",
            "exfiltration_guard", "secret_redaction", "prompt_guard_injection");

    @Test
    void anUnsetOrUnreadableEnvironmentVariableMeansEnforce() {
        assertEquals(HarnessAgentGuardMode.ENFORCE, HarnessAgentGuardMode.fromEnvironment());
    }

    @Test
    void aModeIsNormalizedBeforeItIsAccepted() {
        assertEquals(HarnessAgentGuardMode.OBSERVE, HarnessAgentGuardMode.require(" Observe "));
        assertEquals(HarnessAgentGuardMode.ENFORCE, HarnessAgentGuardMode.require("ENFORCE"));
    }

    @Test
    void anUnknownOrMissingModeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> HarnessAgentGuardMode.require("strict"));
        assertThrows(IllegalArgumentException.class, () -> HarnessAgentGuardMode.require(""));
        assertThrows(IllegalArgumentException.class, () -> HarnessAgentGuardMode.require(null));
    }

    @Test
    void theEnforceModeKeepsTheBuiltInModeOfEveryDefense() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(withOutboundTools(
                HarnessAgentGuardMode.configuration(HarnessAgentGuardMode.ENFORCE)));

        for (String defense : DEFENSES) {
            assertEquals(DefenseMode.ENFORCE, config.mode(defense), defense);
        }
        assertTrue(config.isEnabled());
    }

    @Test
    void theObserveModeMakesEveryDefenseObserve() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(withOutboundTools(
                HarnessAgentGuardMode.configuration(HarnessAgentGuardMode.OBSERVE)));

        for (String defense : DEFENSES) {
            assertEquals(DefenseMode.OBSERVE, config.mode(defense), defense);
            assertTrue(config.isEnabled(defense), defense + " must still detect");
            assertFalse(config.mode(defense).isEnforced(), defense + " must not block");
        }
    }

    @Test
    void theOffModeSwitchesEveryDefenseOff() {
        AgentGuardConfig config = AgentGuardConfig.fromMap(withOutboundTools(
                HarnessAgentGuardMode.configuration(HarnessAgentGuardMode.OFF)));

        assertFalse(config.isEnabled());
        for (String defense : DEFENSES) {
            assertEquals(DefenseMode.OFF, config.mode(defense), defense);
        }
    }

    @Test
    void theModeAndTheOutboundToolsAreReadTogether() {
        // The factory hands the rail one tree that carries both the mode and the added outbound tool.
        Map<String, Object> configuration = withOutboundTools(HarnessAgentGuardMode.configuration("observe"));
        AgentGuardConfig config = AgentGuardConfig.fromMap(configuration);

        assertEquals(DefenseMode.OBSERVE, config.mode("exfiltration_guard"));
        assertTrue(config.getOutboundTools().contains("web_free_search"));
    }

    private static Map<String, Object> withOutboundTools(Map<String, Object> mode) {
        Map<String, Object> configuration = new HashMap<>(mode);
        configuration.put("rules", Map.of("outbound_tools", List.of("web_free_search")));
        return configuration;
    }
}
