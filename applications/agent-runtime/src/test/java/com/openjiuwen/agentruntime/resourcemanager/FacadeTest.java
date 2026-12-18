/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.agentruntime.resourcemanager;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests of {@link ResourceManagerFacade} (port of agent_runtime/resource_manager/facade.py): the facade shares
 * the orchestrator's state ({@code self.state = orchestrator.state}) and its thin pass-throughs reach the same
 * Redis state.
 *
 * @since 2026-12-18
 */
class FacadeTest {
    private static RmRedisFixture fixture;

    private ResourceState state;

    private ResourceManagerFacade facade;

    @BeforeAll
    static void startServer() {
        fixture = RmRedisFixture.start();
    }

    @AfterAll
    static void stopServer() {
        fixture.close();
    }

    @BeforeEach
    void setUp() {
        fixture.flushAll();
        state = fixture.state(true);
        facade = new ResourceManagerFacade(new ResourceOrchestrator(state, new FakeK8sPodClient()));
    }

    @Test
    void state_constructed_isOrchestratorState() {
        // Given / When / Then
        assertThat(facade.state).isSameAs(state);
        assertThat(facade.state()).isSameAs(state);
    }

    @Test
    void declaredPodsAndDropDeclared_declarations_readAndClearStateTable() {
        // Given
        state.addDeclared("sc", Map.of("pod-b", "{}", "pod-a", "{}"));
        // When / Then sorted names; drop returns the removed count and leaves the table empty
        assertThat(facade.declaredPods("sc")).containsExactly("pod-a", "pod-b");
        assertThat(facade.dropDeclared("sc")).isEqualTo(2);
        assertThat(facade.declaredPods("sc")).isEmpty();
        assertThat(facade.dropDeclared("sc")).isZero();
    }

    @Test
    void bumpGenerationAndKnownScopeIds_delegate_toOrchestrator() {
        // Given / When
        int gen1 = facade.bumpGeneration("sc");
        int gen2 = facade.bumpGeneration("sc");
        // Then HINCRBY from 1 and the scope is indexed
        assertThat(gen1).isEqualTo(1);
        assertThat(gen2).isEqualTo(2);
        assertThat(facade.knownScopeIds()).containsExactly("sc");
    }
}
