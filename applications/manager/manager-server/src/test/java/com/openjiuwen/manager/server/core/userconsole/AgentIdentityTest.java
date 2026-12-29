/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server.core.userconsole;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Port of manager_server/tests/unit_tests/test_user_console_agent_identity.py.
 *
 * @since 2026-12-18
 */
class AgentIdentityTest {
    private static final String RUNTIME = "3f2504e0-4f89-11d3-9a0c-0305e82c3301";

    private static final String AGENT = "7c9e6679-7425-40de-944b-e07fc1f90ae7";

    private static final String AGENT_OTHER = "16fd2706-8baf-433b-82eb-8c7fada847da";

    @Test
    void buildAgentId_fixedVectors_matchPython() {
        // Given / When / Then: the Python reference vectors
        assertThat(AgentIdentity.buildAgentId(RUNTIME, AGENT)).isEqualTo("EyMFedy4mZ0b8btF1gxJFjsq4FOl7Pj6m2EYP3Ecmu7");
        assertThat(AgentIdentity.buildAgentId(RUNTIME, AGENT_OTHER))
                .isEqualTo("EyMFedy4mZ0b8btF1gxJFgn49UE0rvnKBhnBACe3wCY");
        assertThat(AgentIdentity.buildAgentId("", AGENT)).isEqualTo("0000000000000000000003n9R8RlRyqVJBUQUv6toL1");
    }

    @Test
    void buildAgentId_caseWhitespaceAndDashes_normalized() {
        // Given: the same ids in different spellings
        String expected = AgentIdentity.buildAgentId(RUNTIME, AGENT);
        // When / Then
        assertThat(AgentIdentity.buildAgentId("  " + RUNTIME.toUpperCase(Locale.ROOT) + " ",
                AGENT.toUpperCase(Locale.ROOT))).isEqualTo(expected);
        assertThat(AgentIdentity.buildAgentId(RUNTIME.replace("-", ""), AGENT.replace("-", ""))).isEqualTo(expected);
    }

    @Test
    void buildAgentId_differentPairs_distinctIds() {
        // Given / When
        Set<String> ids = Set.of(
                AgentIdentity.buildAgentId(RUNTIME, AGENT),
                AgentIdentity.buildAgentId(RUNTIME, AGENT_OTHER),
                AgentIdentity.buildAgentId(AGENT, RUNTIME),
                AgentIdentity.buildAgentId("", AGENT));
        // Then
        assertThat(ids).hasSize(4);
    }

    @Test
    void buildAgentId_anyPair_fixedLengthAlphanumeric() {
        // Given / When
        String value = AgentIdentity.buildAgentId(RUNTIME, AGENT);
        // Then
        assertThat(value).hasSize(AgentIdentity.AGENT_ID_LENGTH).hasSize(43).matches("[0-9A-Za-z]+");
        assertThat(AgentIdentity.buildAgentName(value)).isEqualTo("agent_" + value);
    }

    @Test
    void tryBuildAgentIdentity_validIds_returnsPair() {
        // Given
        String agentId = AgentIdentity.buildAgentId(RUNTIME, AGENT);
        // When
        Map.Entry<String, String> pair = AgentIdentity.tryBuildAgentIdentity(RUNTIME, AGENT).orElseThrow();
        // Then
        assertThat(pair.getKey()).isEqualTo(agentId);
        assertThat(pair.getValue()).isEqualTo("agent_" + agentId);
    }

    @Test
    void tryBuildAgentIdentity_unusableIds_empty() {
        // Given / When / Then
        assertThat(AgentIdentity.tryBuildAgentIdentity("", "")).isEmpty();
        assertThat(AgentIdentity.tryBuildAgentIdentity(RUNTIME, "")).isEmpty();
        assertThat(AgentIdentity.tryBuildAgentIdentity("legacy-tpl", AGENT)).isEmpty();
    }

    @Test
    void buildAgentId_nonUuid_throws() {
        // Given / When / Then
        assertThatThrownBy(() -> AgentIdentity.buildAgentId("legacy-tpl", AGENT))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
