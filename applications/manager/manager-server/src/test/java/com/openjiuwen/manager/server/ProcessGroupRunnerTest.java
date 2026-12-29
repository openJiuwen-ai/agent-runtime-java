/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Tests of {@link ProcessGroupRunner}: port of {@code ProcessGroupRunner} in manager_server/start_services.py.
 *
 * @since 2026-12-18
 */
@DisabledOnOs(OS.WINDOWS)
class ProcessGroupRunnerTest {
    @Test
    void runUntilExit_emptyPlan_returnsTwo() {
        // Given / When / Then: "nothing to launch"
        assertThat(new ProcessGroupRunner(List.of()).runUntilExit()).isEqualTo(ProcessGroupRunner.NOTHING_TO_LAUNCH);
    }

    @Test
    void runUntilExit_childStops_returnsItsCodeAndTerminatesTheOthers() {
        // Given: one long-running child and one that exits with code 3
        List<ServiceLaunchPlan> plan = List.of(
            new ServiceLaunchPlan("sleeper", List.of("sleep", "30")),
            new ServiceLaunchPlan("quitter", List.of("sh", "-c", "exit 3")));
        ProcessGroupRunner runner = new ProcessGroupRunner(plan);
        long started = System.nanoTime();

        // When
        int code = runner.runUntilExit();

        // Then: the first stopped child's code; the sleeper got SIGTERM well before its 30 s
        assertThat(code).isEqualTo(3);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void runUntilExit_interrupted_returns130() {
        // Given: a long-running child and an interrupted thread (Python KeyboardInterrupt)
        ProcessGroupRunner runner = new ProcessGroupRunner(
            List.of(new ServiceLaunchPlan("sleeper", List.of("sleep", "30"))));
        Thread.currentThread().interrupt();

        // When
        int code = runner.runUntilExit();

        // Then
        assertThat(code).isEqualTo(ProcessGroupRunner.INTERRUPTED);
        assertThat(Thread.interrupted()).isTrue();
    }
}
