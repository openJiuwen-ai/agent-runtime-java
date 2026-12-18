/*
 * Copyright (c) 2026 openJiuwen. All rights reserved.
 * Licensed under the Apache License, Version 2.0.
 */

package com.openjiuwen.manager.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.manager.server.infrastructure.Settings;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Tests of {@link StartServices} and {@link LaunchProfile}: port of manager_server/start_services.py
 * ({@code resolve_api_relay_url}, {@code compose_launch_plan}, {@code LaunchProfile}).
 *
 * @since 2026-12-18
 */
class StartServicesTest {
    @ParameterizedTest
    @CsvSource(value = {
        "0.0.0.0,http://127.0.0.1:9000",
        "::,http://127.0.0.1:9000",
        "10.1.2.3,http://10.1.2.3:9000",
    })
    void resolveApiRelayUrl_bindHost_wildcardReplacedByLoopback(String host, String expected) {
        // Given
        Settings settings = Settings.of(Map.of("MANAGER_REST_HOST", host, "MANAGER_REST_PORT", "9000"));

        // When / Then
        assertThat(StartServices.resolveApiRelayUrl(settings)).isEqualTo(expected);
    }

    @Test
    void composeLaunchPlan_apiProfile_launchesManagerMainOnly() {
        // Given / When
        List<ServiceLaunchPlan> plan = StartServices.composeLaunchPlan(LaunchProfile.API, Settings.of(Map.of()));

        // Then
        assertThat(plan).hasSize(1);
        assertThat(plan.get(0).key()).isEqualTo("manager-api");
        assertThat(plan.get(0).argv()).last().isEqualTo(Main.class.getName());
    }

    @Test
    void composeLaunchPlan_uiWithoutDist_throwsRuntimeErrorMessage() {
        // Given: the frontend has not been built
        org.junit.jupiter.api.Assumptions.assumeFalse(Files.isDirectory(StartServices.uiDist()));

        // When / Then
        assertThatThrownBy(() -> StartServices.composeLaunchPlan(LaunchProfile.ALL, Settings.of(Map.of())))
            .isInstanceOf(IllegalStateException.class)
            .hasMessage("manager web dist not found: " + StartServices.uiDist() + "; "
                + "run `npm run build` under applications/manager/manager_web first.");
    }

    @Test
    void launchProfile_values_matchPythonEnum() {
        // Given / When / Then
        assertThat(LaunchProfile.fromValue("all")).contains(LaunchProfile.ALL);
        assertThat(LaunchProfile.fromValue("manager")).contains(LaunchProfile.API);
        assertThat(LaunchProfile.fromValue("web")).contains(LaunchProfile.UI);
        assertThat(LaunchProfile.fromValue("api")).isEmpty();
        assertThat(LaunchProfile.UI.value()).isEqualTo("web");
    }
}
